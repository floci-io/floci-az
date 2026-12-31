package io.floci.az.services.entra;

import io.floci.core.json.CoreJackson;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/** The public startup seed format, translated into directory objects before anything is written. */
final class DirectorySeed {

    private static final ObjectMapper MAPPER = CoreJackson.jsonMapper();

    /** The optional string properties of a seeded user's Graph profile. */
    private static final List<String> USER_PROFILE = List.of("givenName", "jobTitle", "mobilePhone", "officeLocation",
            "preferredLanguage", "surname");
    private static final String BUSINESS_PHONES = "businessPhones";
    private static final String USER_TYPE = "userType";
    private static final Set<String> USER_FIELDS = Stream.concat(USER_PROFILE.stream(), Stream.of("id",
            "userPrincipalName", "displayName", "mail", "accountEnabled", BUSINESS_PHONES, USER_TYPE,
            GraphDirectoryStore.PASSWORD_PROFILE)).collect(Collectors.toUnmodifiableSet());

    private DirectorySeed() {
    }

    static void load(Path file, String defaultTenant, GraphDirectoryStore store) {
        JsonNode root;
        try {
            root = MAPPER.readTree(file.toFile());
        } catch (JacksonException invalidSeed) {
            // Parser context can include a client secret, so keep it out of the startup exception.
            throw new IllegalArgumentException("Cannot read or parse Entra directory seed file: " + file);
        }
        if (root == null || !root.isObject()) {
            throw new IllegalArgumentException("Entra directory seed must be a JSON object.");
        }
        fields(root, Set.of("tenantId", "applications", "users", "groups"));
        String tenant = root.has("tenantId") ? required(root, "tenantId") : defaultTenant;
        List<DirectoryObject> objects = new ArrayList<>();
        Map<String, List<String>> memberships = new LinkedHashMap<>();
        for (JsonNode application : array(root, "applications")) {
            fields(application, Set.of("id", "appId", "displayName", "clientSecret"));
            String appId = required(application, "appId");
            List<ObjectNode> credentials = new ArrayList<>();
            if (application.has("clientSecret")) {
                ObjectNode credential = MAPPER.createObjectNode();
                credential.put("keyId", UUID.nameUUIDFromBytes(appId.getBytes(StandardCharsets.UTF_8)).toString());
                credential.put(GraphDirectoryStore.SECRET_TEXT, required(application, "clientSecret"));
                credentials.add(credential);
            }
            objects.add(GraphDirectoryStore.application(tenant, id(application), appId,
                    optional(application, "displayName", appId), credentials));
        }
        for (JsonNode user : array(root, "users")) {
            fields(user, USER_FIELDS);
            String upn = required(user, "userPrincipalName");
            DirectoryObject object = GraphDirectoryStore.user(tenant, id(user), upn,
                    optional(user, "displayName", upn), optional(user, "mail", null));
            for (String property : USER_PROFILE) {
                String value = optional(user, property, null);
                if (value != null) {
                    object.props().put(property, value);
                }
            }
            if (user.has(BUSINESS_PHONES)) {
                object.props().set(BUSINESS_PHONES, businessPhones(user));
            }
            String userType = optional(user, USER_TYPE, null);
            if (userType != null) {
                if (!Set.of("Member", "Guest").contains(userType)) {
                    throw new IllegalArgumentException("Seed user userType must be Member or Guest.");
                }
                object.props().put(USER_TYPE, userType);
            }
            validateOptionalBoolean(user, "accountEnabled");
            if (user.has("accountEnabled")) {
                object.props().put("accountEnabled", user.get("accountEnabled").asBoolean());
            }
            if (user.has(GraphDirectoryStore.PASSWORD_PROFILE)) {
                JsonNode profile = user.get(GraphDirectoryStore.PASSWORD_PROFILE);
                fields(profile, Set.of("password", "forceChangePasswordNextSignIn", "forceChangePasswordNextSignInWithMfa"));
                if (profile.has("password")) {
                    required(profile, "password");
                }
                validateOptionalBoolean(profile, "forceChangePasswordNextSignIn");
                validateOptionalBoolean(profile, "forceChangePasswordNextSignInWithMfa");
                object.props().set(GraphDirectoryStore.PASSWORD_PROFILE, profile.deepCopy());
            }
            objects.add(object);
        }
        for (JsonNode group : array(root, "groups")) {
            fields(group, Set.of("id", "displayName", "securityEnabled", "members"));
            String id = id(group);
            if (group.has("securityEnabled") && !group.path("securityEnabled").isBoolean()) {
                throw new IllegalArgumentException("Seed group securityEnabled must be a boolean.");
            }
            objects.add(GraphDirectoryStore.group(tenant, id, required(group, "displayName"),
                    group.path("securityEnabled").asBoolean(true)));
            List<String> members = new ArrayList<>();
            for (JsonNode member : array(group, "members")) {
                if (!member.isString() || member.asString().isBlank()) {
                    throw new IllegalArgumentException("Seed group members must contain object ids.");
                }
                members.add(member.asString());
            }
            memberships.put(id, members);
        }
        validate(objects, memberships, tenant, store);
        for (DirectoryObject object : objects) {
            if (store.get(tenant, set(object), object.id()).isEmpty()) {
                store.put(object);
            }
            if (set(object) == DirectoryEntitySet.APPLICATIONS) {
                addServicePrincipal(object, tenant, store);
            }
        }
        memberships.forEach((group, members) -> members.forEach(member ->
                store.addLink(tenant, group, GraphDirectoryStore.MEMBERS, member)));
    }

    /** A registration has a service principal, which app roles are assigned on, as one created through Graph has. */
    private static void addServicePrincipal(DirectoryObject application, String tenant, GraphDirectoryStore store) {
        String appId = application.text("appId");
        if (store.findByAlternateKey(tenant, DirectoryEntitySet.SERVICE_PRINCIPALS, "appId", appId).isEmpty()) {
            store.put(GraphDirectoryStore.servicePrincipal(tenant, TokenIssuer.deterministicGuid("sp:" + appId), appId,
                    application.text("displayName")));
        }
    }

    private static void validate(List<DirectoryObject> objects, Map<String, List<String>> memberships,
                                 String tenant, GraphDirectoryStore store) {
        Map<String, DirectoryObject> byId = new HashMap<>();
        Set<String> alternateKeys = new HashSet<>();
        for (DirectoryObject object : objects) {
            if (byId.putIfAbsent(object.id(), object) != null) {
                throw new IllegalArgumentException("Directory seed contains a duplicate object id.");
            }
            DirectoryEntitySet set = set(object);
            for (DirectoryEntitySet other : DirectoryEntitySet.values()) {
                if (other != set && store.get(tenant, other, object.id()).isPresent()) {
                    throw new IllegalArgumentException("Seed object id belongs to another directory entity set.");
                }
            }
            for (String key : set.alternateKeys()) {
                String value = object.text(key);
                if (!alternateKeys.add(set.setName() + ":" + value.toLowerCase(Locale.ROOT))) {
                    throw new IllegalArgumentException("Directory seed contains a duplicate alternate key.");
                }
                DirectoryObject indexed = store.findByAlternateKey(tenant, set, key, value).orElse(null);
                DirectoryObject existing = store.get(tenant, set, object.id()).orElse(null);
                if ((indexed != null && !indexed.id().equals(object.id()))
                        || (existing != null && !value.equalsIgnoreCase(existing.text(key)))) {
                    throw new IllegalArgumentException("Directory seed alternate key conflicts with an existing object.");
                }
            }
        }
        for (List<String> members : memberships.values()) {
            for (String member : members) {
                DirectoryObject planned = byId.get(member);
                boolean plannedMember = planned != null && (set(planned) == DirectoryEntitySet.USERS
                        || set(planned) == DirectoryEntitySet.GROUPS);
                boolean existingMember = store.get(tenant, DirectoryEntitySet.USERS, member).isPresent()
                        || store.get(tenant, DirectoryEntitySet.GROUPS, member).isPresent();
                if (!plannedMember && !existingMember) {
                    throw new IllegalArgumentException("Seed member must identify a user or group in the seed tenant.");
                }
            }
        }
    }

    private static DirectoryEntitySet set(DirectoryObject object) {
        return switch (object.entitySet()) {
            case "users" -> DirectoryEntitySet.USERS;
            case "groups" -> DirectoryEntitySet.GROUPS;
            case "applications" -> DirectoryEntitySet.APPLICATIONS;
            default -> throw new IllegalArgumentException("Unsupported seed entity set.");
        };
    }

    private static void fields(JsonNode object, Set<String> supported) {
        if (!object.isObject() || object.properties().stream().anyMatch(field -> !supported.contains(field.getKey()))) {
            throw new IllegalArgumentException("Directory seed object contains an unsupported field or shape.");
        }
    }

    private static JsonNode array(JsonNode root, String field) {
        JsonNode value = root.get(field);
        if (value == null) {
            return MAPPER.createArrayNode();
        }
        if (!value.isArray()) {
            throw new IllegalArgumentException("Directory seed " + field + " must be an array.");
        }
        return value;
    }

    private static String id(JsonNode object) {
        String id = required(object, "id");
        if (!id.matches("[A-Za-z0-9._-]+")) {
            throw new IllegalArgumentException("Seed ids may contain only letters, digits, periods, underscores and hyphens.");
        }
        return id;
    }

    private static String required(JsonNode object, String field) {
        JsonNode value = object.get(field);
        if (value == null || !value.isString() || value.asString().isBlank()) {
            throw new IllegalArgumentException("Directory seed requires a non-empty string: " + field);
        }
        return value.asString();
    }

    private static String optional(JsonNode object, String field, String fallback) {
        return object.has(field) && !object.path(field).isNull() ? required(object, field) : fallback;
    }

    /** Graph types this property as a collection but holds a single number in it. */
    private static JsonNode businessPhones(JsonNode user) {
        JsonNode phones = array(user, BUSINESS_PHONES);
        if (phones.size() > 1) {
            throw new IllegalArgumentException("Seed user businessPhones accepts a single number.");
        }
        for (JsonNode phone : phones) {
            if (!phone.isString() || phone.asString().isBlank()) {
                throw new IllegalArgumentException("Seed user businessPhones must contain a non-empty string.");
            }
        }
        return phones.deepCopy();
    }

    private static void validateOptionalBoolean(JsonNode object, String field) {
        JsonNode value = object.get(field);
        if (value != null && !value.isBoolean()) {
            throw new IllegalArgumentException("Seed " + field + " must be a boolean.");
        }
    }
}
