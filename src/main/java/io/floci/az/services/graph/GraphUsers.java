package io.floci.az.services.graph;

import io.floci.az.core.AzureRequest;
import io.floci.az.services.entra.DirectoryEntitySet;
import io.floci.az.services.entra.DirectoryObject;
import io.floci.az.services.entra.GraphDirectoryStore;
import jakarta.ws.rs.core.Response;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Predicate;

/**
 * {@code GET} / {@code POST v1.0/users} and {@code GET} / {@code PATCH} / {@code DELETE v1.0/users/{id | userPrincipalName}}.
 *
 * <p>The list answers Graph's default user properties and filters with {@link DirectoryFilter#USERS}. A deleted
 * user is gone at once, with its group memberships and ownerships; this emulator serves no {@code deletedItems}
 * to restore it from.
 */
final class GraphUsers {

    private static final int MAX_DISPLAY_NAME = 256;
    private static final int MAX_MAIL_NICKNAME = 64;
    private static final Set<String> WRITABLE = Set.of("accountEnabled", "businessPhones", "displayName", "givenName",
            "jobTitle", "mail", "mailNickname", "mobilePhone", "officeLocation", "passwordProfile",
            "preferredLanguage", "surname", "userPrincipalName");
    private static final Set<String> UPDATABLE = WRITABLE;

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

    Response create(AzureRequest request) {
        Map<String, Object> body = responses.readObject(request);
        if (body == null) {
            return responses.badRequest("The request body is not valid JSON.");
        }
        Optional<String> invalid = invalidRequiredCreateProperty(body);
        if (invalid.isPresent()) {
            return responses.badRequest(invalid.get());
        }
        String principalName = (String) body.get("userPrincipalName");
        ObjectNode props = mapper.createObjectNode();
        for (Map.Entry<String, Object> entry : body.entrySet()) {
            if (WRITABLE.contains(entry.getKey()) && entry.getValue() != null) {
                props.set(entry.getKey(), mapper.valueToTree(entry.getValue()));
            }
        }
        DirectoryObject created;
        synchronized (store) {
            if (store.findByAlternateKey(tenantId, DirectoryEntitySet.USERS, "userPrincipalName", principalName)
                    .isPresent()) {
                return responses.badRequest("Another user already has this userPrincipalName.");
            }
            String id = UUID.randomUUID().toString();
            store.put(new DirectoryObject(id, tenantId, DirectoryEntitySet.USERS.setName(), props, null));
            created = store.get(tenantId, DirectoryEntitySet.USERS, id).orElseThrow();
        }
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("@odata.context", graphBase + "$metadata#users/$entity");
        response.putAll(user(created));
        return responses.json(201, response);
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

    Response get(String idOrPrincipalName) {
        return find(idOrPrincipalName)
                .map(found -> {
                    Map<String, Object> body = new LinkedHashMap<>();
                    body.put("@odata.context", graphBase + "$metadata#users/$entity");
                    body.putAll(user(found));
                    return responses.json(200, body);
                })
                .orElseGet(() -> responses.notFound(idOrPrincipalName));
    }

    Response patch(String idOrPrincipalName, AzureRequest request) {
        Map<String, Object> body = responses.readObject(request);
        synchronized (store) {
            Optional<DirectoryObject> current = find(idOrPrincipalName);
            if (current.isEmpty()) {
                return responses.notFound(idOrPrincipalName);
            }
            if (body == null) {
                return responses.badRequest("The request body is not valid JSON.");
            }
            Optional<String> invalid = invalidRequiredUpdateProperty(body);
            if (invalid.isPresent()) {
                return responses.badRequest(invalid.get());
            }
            if (body.containsKey("userPrincipalName")) {
                String principalName = (String) body.get("userPrincipalName");
                Optional<DirectoryObject> existing = store.findByAlternateKey(tenantId, DirectoryEntitySet.USERS,
                        "userPrincipalName", principalName);
                if (existing.isPresent() && !existing.get().id().equals(current.get().id())) {
                    return responses.badRequest("Another user already has this userPrincipalName.");
                }
            }
            DirectoryObject user = current.get();
            ObjectNode props = user.props().deepCopy();
            for (Map.Entry<String, Object> entry : body.entrySet()) {
                if (GraphDirectoryStore.PASSWORD_PROFILE.equals(entry.getKey())) {
                    ObjectNode passwordProfile = props.get(entry.getKey()) instanceof ObjectNode existing
                            ? existing.deepCopy() : mapper.createObjectNode();
                    ObjectNode suppliedProfile = mapper.valueToTree(entry.getValue());
                    passwordProfile.setAll(suppliedProfile);
                    props.set(entry.getKey(), passwordProfile);
                } else if (entry.getValue() == null) {
                    props.remove(entry.getKey());
                } else {
                    props.set(entry.getKey(), mapper.valueToTree(entry.getValue()));
                }
            }
            store.put(new DirectoryObject(user.id(), user.tenantId(), user.entitySet(), props, user.created()));
        }
        return responses.noContent();
    }

    Response delete(String idOrPrincipalName) {
        synchronized (store) {
            Optional<DirectoryObject> user = find(idOrPrincipalName);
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

    private Optional<DirectoryObject> find(String idOrPrincipalName) {
        return store.get(tenantId, DirectoryEntitySet.USERS, idOrPrincipalName)
                .or(() -> store.findByAlternateKey(tenantId, DirectoryEntitySet.USERS, "userPrincipalName",
                        idOrPrincipalName));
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

    private static Optional<String> invalidRequiredUpdateProperty(Map<String, Object> body) {
        for (String property : body.keySet()) {
            if (!UPDATABLE.contains(property)) {
                return Optional.of("Property '" + property + "' cannot be updated.");
            }
        }
        return invalidRequiredProperties(body, false);
    }

    private static Optional<String> invalidRequiredCreateProperty(Map<String, Object> body) {
        for (String property : body.keySet()) {
            if (!WRITABLE.contains(property)
                    && !Set.of("@odata.context", "createdDateTime", "deletedDateTime", "id").contains(property)) {
                return Optional.of("Property '" + property + "' cannot be created.");
            }
        }
        return invalidRequiredProperties(body, true);
    }

    private static Optional<String> invalidRequiredProperties(Map<String, Object> body, boolean requireAll) {
        if (requireAll || body.containsKey("displayName")) {
            Optional<String> displayName = requiredString(body, "displayName", MAX_DISPLAY_NAME);
            if (displayName.isPresent()) {
                return displayName;
            }
        }
        if (requireAll || body.containsKey("mailNickname")) {
            Optional<String> mailNickname = requiredString(body, "mailNickname", MAX_MAIL_NICKNAME);
            if (mailNickname.isPresent()) {
                return mailNickname;
            }
        }
        if (requireAll || body.containsKey("userPrincipalName")) {
            Optional<String> userPrincipalName = requiredString(body, "userPrincipalName", Integer.MAX_VALUE);
            if (userPrincipalName.isPresent()) {
                return userPrincipalName;
            }
        }
        if (requireAll || body.containsKey("accountEnabled")) {
            Optional<String> accountEnabled = requiredBoolean(body, "accountEnabled");
            if (accountEnabled.isPresent()) {
                return accountEnabled;
            }
        }
        if (requireAll || body.containsKey("passwordProfile")) {
            Optional<String> passwordProfile = invalidPasswordProfile(body.get("passwordProfile"), requireAll);
            if (passwordProfile.isPresent()) {
                return passwordProfile;
            }
        }
        if (body.containsKey("mail")) {
            Object value = body.get("mail");
            if (value == null && !requireAll) {
                return Optional.of(requiredValue("mail"));
            }
            if (value != null) {
                Optional<String> mail = requiredString(value, "mail", Integer.MAX_VALUE);
                if (mail.isPresent()) {
                    return mail;
                }
            }
        }
        if (body.containsKey("businessPhones")) {
            Object value = body.get("businessPhones");
            if (value == null) {
                return Optional.of(requiredValue("businessPhones"));
            }
            if (!(value instanceof List<?> phones) || phones.size() > 1
                    || phones.stream().anyMatch(phone -> !(phone instanceof String))) {
                return Optional.of(invalidValue("businessPhones"));
            }
        }
        for (String property : List.of("givenName", "jobTitle", "mobilePhone", "officeLocation",
                "preferredLanguage", "surname")) {
            Object value = body.get(property);
            if (value != null && !(value instanceof String)) {
                return Optional.of(invalidValue(property));
            }
        }
        return Optional.empty();
    }

    private static Optional<String> invalidPasswordProfile(Object value, boolean requireAll) {
        if (value == null) {
            return Optional.of(requiredValue("passwordProfile"));
        }
        if (!(value instanceof Map<?, ?> profile)) {
            return Optional.of(invalidValue("passwordProfile"));
        }
        List<String> passwordFlags = List.of("forceChangePasswordNextSignIn",
                "forceChangePasswordNextSignInWithMfa");
        for (Object property : profile.keySet()) {
            if (!"password".equals(property) && !passwordFlags.contains(property)) {
                return Optional.of("Property 'passwordProfile." + property + "' cannot be "
                        + (requireAll ? "created." : "updated."));
            }
        }
        if (requireAll || profile.containsKey("password")) {
            Optional<String> password = requiredString(profile.get("password"), "passwordProfile.password",
                    Integer.MAX_VALUE);
            if (password.isPresent()) {
                return password;
            }
        }
        for (String flag : passwordFlags) {
            if (profile.containsKey(flag) && !(profile.get(flag) instanceof Boolean)) {
                return Optional.of(invalidValue("passwordProfile." + flag));
            }
        }
        return Optional.empty();
    }

    private static Optional<String> requiredBoolean(Map<String, Object> body, String property) {
        Object value = body.get(property);
        if (value == null) {
            return Optional.of(requiredValue(property));
        }
        if (!(value instanceof Boolean)) {
            return Optional.of(invalidValue(property));
        }
        return Optional.empty();
    }

    private static Optional<String> requiredString(Map<String, Object> body, String property, int maxLength) {
        return requiredString(body.get(property), property, maxLength);
    }

    private static Optional<String> requiredString(Object value, String property, int maxLength) {
        if (value == null) {
            return Optional.of(requiredValue(property));
        }
        if (!(value instanceof String text) || text.isBlank() || text.length() > maxLength) {
            return Optional.of(invalidValue(property));
        }
        return Optional.empty();
    }

    private static String requiredValue(String property) {
        return "A value is required for property '" + property + "' of resource 'User'.";
    }

    private static String invalidValue(String property) {
        return "Invalid value specified for property '" + property + "' of resource 'User'.";
    }
}
