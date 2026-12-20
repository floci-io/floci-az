package io.floci.az.services.aks;

import io.floci.az.config.EmulatorConfig;
import io.floci.az.core.docker.ContainerLifecycleManager;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.mock;

class AksClusterManagerOidcTest {
    @Test
    void concurrentStartsUseTheSamePersistedKey(@TempDir Path data) throws Exception {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.storage().persistentPath()).thenReturn(data.toString());
        CyclicBarrier start = new CyclicBarrier(2);
        try (ExecutorService executor = Executors.newSingleThreadExecutor()) {
            Future<AksOidcKeyProvider> first = executor.submit(() -> {
                start.await(10, TimeUnit.SECONDS);
                return new AksOidcKeyProvider(config);
            });
            start.await(10, TimeUnit.SECONDS);
            AksOidcKeyProvider second = new AksOidcKeyProvider(config);
            assertEquals(second.jwks(), first.get(30, TimeUnit.SECONDS).jwks());
            assertEquals(second.jwks(), new AksOidcKeyProvider(config).jwks());
        }
    }

    @Test
    void reloadingTheKeyPreservesThePublishedJwks(@TempDir Path data) {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.storage().persistentPath()).thenReturn(data.toString());
        var original = new AksOidcKeyProvider(config);
        var reloaded = new AksOidcKeyProvider(config);
        assertEquals(original.jwks(), reloaded.jwks());
        assertEquals(original.privateKey(), reloaded.privateKey());
    }

    @Test
    void onlyEnabledClustersOverrideTheServiceAccountDefaults() {
        var manager = new AksClusterManager(null, mock(ContainerLifecycleManager.class), null, null, null);
        String issuer = "http://eastus.oic.prod-aks.azure.com:4577/tenant/cluster/";
        String prefix = "--kube-apiserver-arg=";
        var args = manager.k3sServerArgs("cluster", issuer);
        assertTrue(args.contains(prefix + "service-account-issuer=" + issuer));
        assertTrue(args.contains(prefix + "service-account-signing-key-file=/etc/floci/aks-oidc.pem"));
        assertTrue(args.contains(prefix + "service-account-key-file=/etc/floci/aks-oidc.pem"));
        assertTrue(args.contains(prefix + "api-audiences=https://kubernetes.default.svc.cluster.local,k3s,"
                + issuer));
        assertTrue(args.stream().noneMatch(arg -> arg.contains("api://AzureADTokenExchange")));
        assertTrue(manager.k3sServerArgs("cluster", null).stream().noneMatch(arg -> arg.startsWith(prefix)));
    }
}
