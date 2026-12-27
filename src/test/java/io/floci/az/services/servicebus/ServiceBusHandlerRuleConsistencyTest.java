package io.floci.az.services.servicebus;

import io.floci.az.config.EmulatorConfig;
import io.floci.az.core.StoredObject;
import io.floci.core.json.CoreJackson;
import io.floci.core.storage.StorageBackend;
import io.floci.core.storage.StorageFactory;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
import tools.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

class ServiceBusHandlerRuleConsistencyTest {

    private static final ObjectMapper MAPPER = CoreJackson.jsonMapper();

    @Test
    @SuppressWarnings("unchecked")
    void failedBrokerUpdateDoesNotDeleteStoredRule() throws Exception {
        String key = "sb/account/namespace/topics/topic/subscriptions/subscription/rules/existing";
        ServiceBusModels.RuleEntity rule = ServiceBusModels.RuleEntity.trueFilter(
                "topic", "subscription", "existing");
        StoredObject stored = new StoredObject(
                key, MAPPER.writeValueAsBytes(rule), Map.of(), Instant.now(), key);
        StorageBackend<String, StoredObject> store = mock(StorageBackend.class);
        StorageFactory storageFactory = mock(StorageFactory.class);
        ServiceBusNamespaceManager namespaceManager = mock(ServiceBusNamespaceManager.class);
        when(storageFactory.<StoredObject>create("servicebus")).thenReturn(store);
        when(store.get(key)).thenReturn(Optional.of(stored));
        when(store.scan(any())).thenReturn(List.of(stored));
        doThrow(new IllegalStateException("Jolokia unavailable"))
                .when(namespaceManager)
                .jolokiaUpdateSubscriptionFilter(
                        anyString(), anyString(), anyString(), anyString());
        ServiceBusHandler handler = new ServiceBusHandler(
                mock(EmulatorConfig.class), namespaceManager, storageFactory);

        Response response = handler.handleDeleteRule(
                "account", "namespace", "topic", "subscription", "existing");

        assertEquals(500, response.getStatus());
        verify(store, never()).delete(key);
        verify(store, never()).put(anyString(), any());
        verify(store, never()).apply(any());
        verify(namespaceManager).jolokiaUpdateSubscriptionFilter(
                "namespace", "topic", "subscription", ServiceBusRuleSelector.MATCH_NONE);
    }

    @Test
    @SuppressWarnings("unchecked")
    void ruleStoredUnderATooLongNameCanStillBeUpdated() throws Exception {
        String name = "r".repeat(51);
        String key = "sb/account/namespace/topics/topic/subscriptions/subscription/rules/" + name;
        ServiceBusModels.RuleEntity rule = ServiceBusModels.RuleEntity.trueFilter("topic", "subscription", name);
        StoredObject stored = new StoredObject(
                key, MAPPER.writeValueAsBytes(rule), Map.of(), Instant.now(), key);
        StorageBackend<String, StoredObject> store = mock(StorageBackend.class);
        StorageFactory storageFactory = mock(StorageFactory.class);
        when(storageFactory.<StoredObject>create("servicebus")).thenReturn(store);
        when(store.get(key)).thenReturn(Optional.of(stored));
        when(store.scan(any())).thenReturn(List.of(stored));
        ServiceBusHandler handler = new ServiceBusHandler(
                mock(EmulatorConfig.class), mock(ServiceBusNamespaceManager.class), storageFactory);

        assertEquals(200, handler.putRule("account", "namespace", rule).getStatus());
    }

    @Test
    @SuppressWarnings("unchecked")
    void replacementCommitsStorageAfterBrokerUpdate() throws Exception {
        String oldKey = "sb/account/namespace/topics/topic/subscriptions/subscription/rules/old";
        String newKey = "sb/account/namespace/topics/topic/subscriptions/subscription/rules/new";
        ServiceBusModels.RuleEntity oldRule = ServiceBusModels.RuleEntity.trueFilter(
                "topic", "subscription", "old");
        ServiceBusModels.RuleEntity newRule = ServiceBusModels.RuleEntity.trueFilter(
                "topic", "subscription", "new");
        StoredObject stored = new StoredObject(
                oldKey, MAPPER.writeValueAsBytes(oldRule), Map.of(), Instant.now(), oldKey);
        StorageBackend<String, StoredObject> store = mock(StorageBackend.class);
        StorageFactory storageFactory = mock(StorageFactory.class);
        ServiceBusNamespaceManager namespaceManager = mock(ServiceBusNamespaceManager.class);
        when(storageFactory.<StoredObject>create("servicebus")).thenReturn(store);
        when(store.scan(any())).thenReturn(List.of(stored));
        ServiceBusHandler handler = new ServiceBusHandler(
                mock(EmulatorConfig.class), namespaceManager, storageFactory);

        Response response = handler.replaceRules(
                "account", "namespace", "topic", "subscription", List.of(newRule));

        assertEquals(200, response.getStatus());
        InOrder mutation = inOrder(namespaceManager, store);
        mutation.verify(namespaceManager).jolokiaUpdateSubscriptionFilter(
                "namespace", "topic", "subscription", ServiceBusRuleSelector.MATCH_ALL);
        mutation.verify(store).apply(
                argThat(batch -> batch.puts().keySet().equals(Set.of(newKey)) && batch.deletes().equals(Set.of(oldKey))));
    }

    @Test
    @SuppressWarnings("unchecked")
    void failedStorageBatchRetriesPreviousBrokerFilter() throws Exception {
        String oldKey = "sb/account/namespace/topics/topic/subscriptions/subscription/rules/old";
        ServiceBusModels.RuleEntity oldRule = new ServiceBusModels.RuleEntity(
                "topic", "subscription", "old", "FalseFilter",
                null, null, null, null, null, null, null, null, null,
                Map.of(), Map.of(), null, Instant.EPOCH);
        ServiceBusModels.RuleEntity newRule = ServiceBusModels.RuleEntity.trueFilter(
                "topic", "subscription", "new");
        StoredObject stored = new StoredObject(
                oldKey, MAPPER.writeValueAsBytes(oldRule), Map.of(), Instant.now(), oldKey);
        StorageBackend<String, StoredObject> store = mock(StorageBackend.class);
        StorageFactory storageFactory = mock(StorageFactory.class);
        ServiceBusNamespaceManager namespaceManager = mock(ServiceBusNamespaceManager.class);
        when(storageFactory.<StoredObject>create("servicebus")).thenReturn(store);
        when(store.scan(any())).thenReturn(List.of(stored));
        doThrow(new IllegalStateException("storage unavailable"))
                .when(store).apply(any());
        doNothing()
                .doThrow(new IllegalStateException("first rollback failed"))
                .doNothing()
                .when(namespaceManager).jolokiaUpdateSubscriptionFilter(
                        anyString(), anyString(), anyString(), anyString());
        ServiceBusHandler handler = new ServiceBusHandler(
                mock(EmulatorConfig.class), namespaceManager, storageFactory);

        Response response = handler.replaceRules(
                "account", "namespace", "topic", "subscription", List.of(newRule));

        assertEquals(500, response.getStatus());
        InOrder mutation = inOrder(namespaceManager, store);
        mutation.verify(namespaceManager).jolokiaUpdateSubscriptionFilter(
                "namespace", "topic", "subscription", ServiceBusRuleSelector.MATCH_ALL);
        mutation.verify(store).apply(any());
        mutation.verify(namespaceManager, times(2)).jolokiaUpdateSubscriptionFilter(
                "namespace", "topic", "subscription", ServiceBusRuleSelector.MATCH_NONE);
    }

    @Test
    @SuppressWarnings("unchecked")
    void exhaustedBrokerRollbackLeavesNamespaceRunning() throws Exception {
        String oldKey = "sb/account/namespace/topics/topic/subscriptions/subscription/rules/old";
        ServiceBusModels.RuleEntity oldRule = new ServiceBusModels.RuleEntity(
                "topic", "subscription", "old", "FalseFilter",
                null, null, null, null, null, null, null, null, null,
                Map.of(), Map.of(), null, Instant.EPOCH);
        ServiceBusModels.RuleEntity newRule = ServiceBusModels.RuleEntity.trueFilter(
                "topic", "subscription", "new");
        StoredObject stored = new StoredObject(
                oldKey, MAPPER.writeValueAsBytes(oldRule), Map.of(), Instant.now(), oldKey);
        StorageBackend<String, StoredObject> store = mock(StorageBackend.class);
        StorageFactory storageFactory = mock(StorageFactory.class);
        ServiceBusNamespaceManager namespaceManager = mock(ServiceBusNamespaceManager.class);
        when(storageFactory.<StoredObject>create("servicebus")).thenReturn(store);
        when(store.scan(any())).thenReturn(List.of(stored));
        doThrow(new IllegalStateException("storage unavailable"))
                .when(store).apply(any());
        doNothing()
                .doThrow(new IllegalStateException("rollback failed"))
                .doThrow(new IllegalStateException("rollback failed"))
                .doThrow(new IllegalStateException("rollback failed"))
                .when(namespaceManager).jolokiaUpdateSubscriptionFilter(
                        anyString(), anyString(), anyString(), anyString());
        ServiceBusHandler handler = new ServiceBusHandler(
                mock(EmulatorConfig.class), namespaceManager, storageFactory);

        Response response = handler.replaceRules(
                "account", "namespace", "topic", "subscription", List.of(newRule));

        assertEquals(500, response.getStatus());
        InOrder mutation = inOrder(namespaceManager, store);
        mutation.verify(namespaceManager).jolokiaUpdateSubscriptionFilter(
                "namespace", "topic", "subscription", ServiceBusRuleSelector.MATCH_ALL);
        mutation.verify(store).apply(any());
        mutation.verify(namespaceManager, times(3)).jolokiaUpdateSubscriptionFilter(
                "namespace", "topic", "subscription", ServiceBusRuleSelector.MATCH_NONE);
        verifyNoMoreInteractions(namespaceManager);
        verify(store, never()).delete(anyString());
        verify(store, never()).put(anyString(), any());
    }
}
