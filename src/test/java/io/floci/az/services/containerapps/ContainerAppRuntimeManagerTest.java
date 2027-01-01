package io.floci.az.services.containerapps;

import io.floci.az.config.EmulatorConfig;
import io.floci.az.core.docker.ContainerBuilder;
import io.floci.az.core.docker.ContainerLifecycleManager;
import io.floci.az.core.docker.ContainerSpec;
import io.floci.az.services.acr.AcrHandler;
import io.floci.az.services.containerapps.ContainerAppsModels.ContainerAppState;
import io.floci.az.services.containerapps.ContainerAppsModels.RevisionState;
import io.floci.az.services.keyvault.KeyVaultHandler;
import io.floci.core.json.CoreJackson;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.net.ServerSocket;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.RETURNS_SELF;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ContainerAppRuntimeManagerTest {

    private static final ObjectMapper MAPPER = CoreJackson.jsonMapper();
    private static final String ENVIRONMENT_ID = "/subscriptions/sub/resourcegroups/rg/providers/"
            + "microsoft.app/managedenvironments/env";
    private static final Map<String, String> ENVIRONMENT_LABELS = Map.of(
            "io.floci.service", "containerapps",
            "floci_containerapps_environment", ENVIRONMENT_ID);
    private static final Map<String, String> REPLICA_LABELS = Map.of(
            "io.floci", "az",
            "io.floci.service", "containerapps",
            "io.floci.resource-id", "app",
            "io.floci.subscription", "sub",
            "io.floci.resource-group", "rg",
            "io.floci.location", "westeurope",
            "floci_containerapps_environment", ENVIRONMENT_ID);

    private ContainerBuilder containerBuilder;
    private ContainerBuilder.Builder builder;
    private ContainerLifecycleManager lifecycleManager;
    private ContainerAppRuntimeManager runtimeManager;
    private KeyVaultHandler keyVault;
    private AcrHandler acr;

    @BeforeEach
    void setUp() {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.docker().network()).thenReturn(Optional.of("test-network"));
        when(config.services().containerApps().ingressTimeoutSeconds()).thenReturn(1);
        containerBuilder = mock(ContainerBuilder.class);
        builder = mock(ContainerBuilder.Builder.class, RETURNS_SELF);
        lifecycleManager = mock(ContainerLifecycleManager.class);
        when(containerBuilder.newContainer(any())).thenReturn(builder);
        keyVault = mock(KeyVaultHandler.class);
        acr = mock(AcrHandler.class);
        when(acr.pullReference(any())).thenAnswer(call -> call.getArgument(0));
        runtimeManager = new ContainerAppRuntimeManager(containerBuilder, lifecycleManager, config, keyVault, acr);
    }

    @Test
    void aKeyVaultReferenceSecretResolvesFromTheVault() throws Exception {
        when(keyVault.secretValue("kv-repro", "token", null)).thenReturn(Optional.of("hello"));
        when(keyVault.secretValue("kv-repro", "token", "0123abcd")).thenReturn(Optional.of("pinned"));
        when(keyVault.secretValue("localvault", "db", null)).thenReturn(Optional.of("local"));
        when(keyVault.secretValue("govvault", "token", null)).thenReturn(Optional.of("gov"));

        Map<String, String> secrets = runtimeManager.secrets(MAPPER.readTree("""
                {"secrets": [
                  {"name": "plain", "value": "inline"},
                  {"name": "token", "keyVaultUrl": "https://KV-Repro.vault.azure.net/secrets/token", "identity": "System"},
                  {"name": "pinned", "keyVaultUrl": "https://kv-repro.vault.azure.net:4577/secrets/token/0123abcd"},
                  {"name": "db", "keyVaultUrl": "http://localhost:4577/localvault-keyvault/secrets/db"},
                  {"name": "gov", "keyVaultUrl": "https://govvault.vault.usgovcloudapi.net/secrets/token"},
                  {"name": "nullvalue", "value": null, "keyVaultUrl": "https://kv-repro.vault.azure.net/secrets/token"},
                  {"name": "emptyvalue", "value": "", "keyVaultUrl": "https://kv-repro.vault.azure.net/secrets/token"}
                ]}
                """));

        assertEquals(Map.of("plain", "inline", "token", "hello", "pinned", "pinned", "db", "local", "gov", "gov",
                "nullvalue", "hello", "emptyvalue", "hello"), secrets);
    }

    @Test
    void anEmptyValueWithoutAKeyVaultReferenceStaysEmpty() throws Exception {
        Map<String, String> secrets = runtimeManager.secrets(MAPPER.readTree("""
                {"secrets": [
                  {"name": "empty", "value": ""},
                  {"name": "nullurl", "value": "", "keyVaultUrl": null},
                  {"name": "emptyurl", "value": "", "keyVaultUrl": ""}
                ]}
                """));

        assertEquals(Map.of("empty", "", "nullurl", "", "emptyurl", ""), secrets);
    }

    @Test
    void aKeyVaultReferenceThatResolvesToNothingIsLeftOut() throws Exception {
        when(keyVault.secretValue(any(), any(), any())).thenReturn(Optional.empty());

        Map<String, String> secrets = runtimeManager.secrets(MAPPER.readTree("""
                {"secrets": [
                  {"name": "missing", "keyVaultUrl": "https://kv.vault.azure.net/secrets/absent"},
                  {"name": "emptyvalue", "value": "", "keyVaultUrl": "https://kv.vault.azure.net/secrets/absent"},
                  {"name": "notavault", "keyVaultUrl": "https://example.com/secrets/absent"},
                  {"name": "notasecret", "keyVaultUrl": "https://kv.vault.azure.net/keys/absent"},
                  {"name": "nestedhost", "keyVaultUrl": "https://a.kv.vault.azure.net/secrets/absent"}
                ]}
                """));

        assertTrue(secrets.isEmpty(), secrets.toString());
    }

    @Test
    void replicaContainersShareLeaderNetworkNamespace() throws Exception {
        ContainerSpec leaderSpec = new ContainerSpec("leader-image");
        ContainerSpec sidecarSpec = new ContainerSpec("sidecar-image");
        when(builder.build()).thenReturn(leaderSpec, sidecarSpec);
        when(lifecycleManager.createAndStart(leaderSpec))
                .thenReturn(new ContainerLifecycleManager.ContainerInfo("leader-id", Map.of()));
        when(lifecycleManager.createAndStart(sidecarSpec))
                .thenReturn(new ContainerLifecycleManager.ContainerInfo("sidecar-id", Map.of()));
        when(lifecycleManager.containerAddresses("leader-id")).thenReturn(List.of("172.18.0.9"));

        ContainerAppState app = app();
        RevisionState revision = revision("""
                {"containers":[
                  {"name":"main","image":"leader-image"},
                  {"name":"metrics","image":"sidecar-image"}
                ]}
                """);
        runtimeManager.startRevision(app, revision, MAPPER.readTree("{}"), 1, 0);

        verify(builder).withDockerNetwork(Optional.of("test-network"));
        verify(builder).withNetworkMode("container:leader-id");
        verify(builder, times(2)).withLabels(REPLICA_LABELS);
        assertTrue(runtimeManager.isInternalCaller("172.18.0.9", ENVIRONMENT_ID));
        assertFalse(runtimeManager.isInternalCaller("172.18.0.9", ENVIRONMENT_ID + "-other"));
        assertFalse(runtimeManager.isInternalCaller("172.18.0.10", ENVIRONMENT_ID));
        assertFalse(runtimeManager.isInternalCaller("192.168.1.9", ENVIRONMENT_ID));
    }

    @Test
    void everyContainerStartsFromTheReferenceItsRegistryIsPulledBy() throws Exception {
        when(acr.pullReference("crrepro.azurecr.io/web:v1")).thenReturn("localhost:5000/crrepro/web:v1");
        ContainerSpec webSpec = new ContainerSpec("web");
        ContainerSpec proxySpec = new ContainerSpec("proxy");
        when(builder.build()).thenReturn(webSpec, proxySpec);
        when(lifecycleManager.createAndStart(any()))
                .thenReturn(new ContainerLifecycleManager.ContainerInfo("id", Map.of()));
        RevisionState revision = revision("""
                {"containers":[
                  {"name":"proxy","image":"nginx:alpine"},
                  {"name":"web","image":"crrepro.azurecr.io/web:v1"}
                ]}
                """);

        runtimeManager.startRevision(app(), revision, MAPPER.readTree("{}"), 1, 0);

        verify(containerBuilder).newContainer("nginx:alpine");
        verify(containerBuilder).newContainer("localhost:5000/crrepro/web:v1");
        assertEquals("crrepro.azurecr.io/web:v1",
                revision.getTemplate().path("containers").path(1).path("image").asString());
    }

    @Test
    void rejectsCallerBeforeAnyManagedRuntimeStarts() {
        assertFalse(runtimeManager.isInternalCaller("172.18.0.4", ENVIRONMENT_ID));
    }

    @Test
    void authorizesLabeledEnvironmentCallerAfterManagerRestart() {
        when(lifecycleManager.runningContainerAddresses(ENVIRONMENT_LABELS))
                .thenReturn(List.of("172.18.0.4"));

        assertTrue(runtimeManager.isInternalCaller("172.18.0.4", ENVIRONMENT_ID));
        assertFalse(runtimeManager.isInternalCaller("172.18.0.5", ENVIRONMENT_ID));
    }

    @Test
    void endpointsRoundRobinAndSkipUnreachableReplicas() throws Exception {
        try (ServerSocket firstServer = new ServerSocket(0);
             ServerSocket secondServer = new ServerSocket(0)) {
            ContainerSpec firstSpec = new ContainerSpec("image");
            ContainerSpec secondSpec = new ContainerSpec("image-replica-2");
            when(builder.build()).thenReturn(firstSpec, secondSpec);
            var firstEndpoint = new ContainerLifecycleManager.EndpointInfo("localhost", firstServer.getLocalPort());
            var secondEndpoint = new ContainerLifecycleManager.EndpointInfo("localhost", secondServer.getLocalPort());
            when(lifecycleManager.createAndStart(firstSpec)).thenReturn(
                    new ContainerLifecycleManager.ContainerInfo("first-id", Map.of(8080, firstEndpoint)));
            when(lifecycleManager.createAndStart(secondSpec)).thenReturn(
                    new ContainerLifecycleManager.ContainerInfo("second-id", Map.of(8080, secondEndpoint)));

            ContainerAppState app = app();
            RevisionState revision = revision("{\"containers\":[{\"name\":\"web\",\"image\":\"image\"}]}");
            runtimeManager.startRevision(app, revision, MAPPER.readTree("{}"), 2, 8080);

            assertEquals(firstEndpoint, runtimeManager.endpoint(app, revision.getName()).orElseThrow());
            assertEquals(secondEndpoint, runtimeManager.endpoint(app, revision.getName()).orElseThrow());

            firstServer.close();
            assertEquals(secondEndpoint, runtimeManager.endpoint(app, revision.getName()).orElseThrow());
        }
    }

    private static ContainerAppState app() throws Exception {
        JsonNode document = MAPPER.readTree("{\"location\":\"westeurope\",\"properties\":{\"environmentId\":\""
                + ENVIRONMENT_ID + "\"}}");
        return new ContainerAppState("sub", "rg", "app", document, Instant.now());
    }

    private static RevisionState revision(String template) throws Exception {
        return new RevisionState("app--v1", MAPPER.readTree(template), false, 0, "app--v1.example");
    }
}
