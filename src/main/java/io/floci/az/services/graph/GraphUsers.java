package io.floci.az.services.graph;

import io.floci.az.core.AzureRequest;
import io.floci.az.services.entra.DirectoryEntitySet;
import io.floci.az.services.entra.DirectoryObject;
import io.floci.az.services.entra.GraphDirectoryStore;
import jakarta.ws.rs.core.Response;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Predicate;

/**
 * {@code GET v1.0/users} and {@code DELETE v1.0/users/{id | userPrincipalName}}.
 *
 * <p>The list answers Graph's default user properties and filters with {@link DirectoryFilter#USERS}. A deleted
 * user is gone at once, with its group memberships and ownerships; this emulator serves no {@code deletedItems}
 * to restore it from.
 */
final class GraphUsers {

    private final GraphDirectoryStore store;
    private final ObjectMapper mapper;
    private final GraphResponses responses;
    private final String tenantId;
    private final String graphBase;

    GraphUsers(GraphDirectoryStore store, ObjectMapper mapper, GraphResponses responses, String tenantId,
               String graphBase) {
        this.store = store;
        this.mapper = mapper;
        this.responses = responses;
        this.tenantId = tenantId;
        this.graphBase = graphBase;
    }

    Response list(AzureRequest request) {
        Predicate<DirectoryObject> filter;
        try {
            filter = DirectoryFilter.USERS.compile(request.queryParams().get("$filter"));
        } catch (IllegalArgumentException e) {
            return responses.badRequest(e.getMessage());
        }
        List<Map<String, Object>> users = store.list(tenantId, DirectoryEntitySet.USERS).stream()
                .filter(filter)
                .sorted(Comparator.comparing(DirectoryObject::id))
                .map(this::user)
                .toList();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("@odata.context", graphBase + "$metadata#users");
        body.put("value", users);
        return responses.json(200, body);
    }

    Response delete(String idOrPrincipalName) {
        synchronized (store) {
            Optional<DirectoryObject> user = store.get(tenantId, DirectoryEntitySet.USERS, idOrPrincipalName)
                    .or(() -> store.findByAlternateKey(tenantId, DirectoryEntitySet.USERS, "userPrincipalName",
                            idOrPrincipalName));
            if (user.isEmpty()) {
                return responses.notFound(idOrPrincipalName);
            }
            String id = user.get().id();
            for (String navigation : List.of(GraphDirectoryStore.MEMBERS, GraphDirectoryStore.OWNERS)) {
                for (String source : store.linkSources(tenantId, navigation, id)) {
                    store.removeLink(tenantId, source, navigation, id);
                }
            }
            store.delete(tenantId, DirectoryEntitySet.USERS, id);
        }
        return responses.noContent();
    }

    /** The Graph {@code user} resource with the default properties a collection answers. */
    private Map<String, Object> user(DirectoryObject user) {
        JsonNode props = user.props();
        Map<String, Object> body = new LinkedHashMap<>();
        Object phones = value(props, "businessPhones");
        body.put("businessPhones", phones == null ? List.of() : phones);
        for (String property : List.of("displayName", "givenName", "jobTitle", "mail", "mobilePhone",
                "officeLocation", "preferredLanguage", "surname", "userPrincipalName")) {
            body.put(property, value(props, property));
        }
        body.put("id", user.id());
        return body;
    }

    private Object value(JsonNode props, String property) {
        JsonNode node = props.get(property);
        return node == null || node.isNull() ? null : mapper.convertValue(node, Object.class);
    }
}
