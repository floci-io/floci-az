package io.floci.az.services.aks;

import io.floci.az.core.docker.ContainerLifecycleManager;
import io.floci.az.core.docker.ContainerLifecycleManager.ExecResult;
import io.floci.az.services.aks.AksModels.ManagedCluster;
import io.floci.az.testing.CapturedLogs;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.charset.StandardCharsets;
import java.util.Base64;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class AksClusterManagerKubeconfigTest {

    private final CapturedLogs logs = new CapturedLogs(AksClusterManager.class);

    private ContainerLifecycleManager containers;
    private AksClusterManager manager;
    private ManagedCluster cluster;

    @BeforeEach
    void setUp() {
        containers = mock(ContainerLifecycleManager.class);
        manager = new AksClusterManager(null, containers, null, null, null);
        cluster = new ManagedCluster();
        cluster.setName("cluster");
        cluster.setContainerId("k3s");
        cluster.setEndpoint("https://localhost:6443");
    }

    @AfterEach
    void stopCapturing() {
        logs.close();
    }

    @Test
    void theKubeconfigIsStoredWithThePublicEndpoint() {
        answerWith(new ExecResult(0, """
                clusters:
                - cluster:
                    certificate-authority-data: Q0E=
                    server: https://127.0.0.1:6443
                """));

        assertTrue(manager.finalizeCluster(cluster));

        assertEquals("""
                clusters:
                - cluster:
                    certificate-authority-data: Q0E=
                    server: https://localhost:6443
                """, new String(Base64.getDecoder().decode(cluster.getKubeconfig()), StandardCharsets.UTF_8));
        assertEquals("Q0E=", cluster.getCaData());
    }

    @Test
    void anErrorReadingTheFileIsNotStoredAsTheKubeconfig() {
        answerWith(new ExecResult(1, "cat: can't open '/etc/rancher/k3s/k3s.yaml': No such file or directory"));

        assertFalse(manager.finalizeCluster(cluster));

        assertNull(cluster.getKubeconfig());
    }

    @ParameterizedTest
    @ValueSource(ints = {-1, 1})
    void aReadThatStopsHalfwayStoresNothingAndLogsNoneOfIt(int exitCode) {
        answerWith(new ExecResult(exitCode, "client-key-data: U0VDUkVU"));

        assertFalse(manager.finalizeCluster(cluster));

        assertNull(cluster.getKubeconfig());
        assertEquals(1, logs.messages().size());
        assertFalse(logs.messages().getFirst().contains("U0VDUkVU"), logs.messages().getFirst());
    }

    private void answerWith(ExecResult result) {
        when(containers.execInContainerWithin(any(), eq("k3s"), any(String[].class))).thenReturn(result);
    }
}
