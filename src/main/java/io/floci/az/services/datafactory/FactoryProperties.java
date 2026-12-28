package io.floci.az.services.datafactory;

import io.floci.az.core.arm.ArmJson;
import io.floci.az.core.arm.ArmResourceId;
import jakarta.ws.rs.core.Response;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * What Azure checks in the {@code properties} of a factory before it writes one, as recorded unless a comment says
 * otherwise. The shapes come first, all in one answer; the contents of the objects come after the factory's name.
 */
final class FactoryProperties {

    static final String ENCRYPTION = "encryption";
    static final String GLOBAL_PARAMETERS = "globalParameters";
    static final String PUBLIC_NETWORK_ACCESS = "publicNetworkAccess";
    static final String PURVIEW_CONFIGURATION = "purviewConfiguration";
    static final String REPO_CONFIGURATION = "repoConfiguration";

    /** Properties only the service sets: the spec's read-only ones and the two a read of a factory adds. */
    private static final List<String> READ_ONLY = List.of("provisioningState", "createTime", "version",
            "factoryStatistics", "trustModeClaimForMi");

    /** In the order Azure lists their errors. */
    private static final List<String> OBJECTS =
            List.of(ENCRYPTION, GLOBAL_PARAMETERS, PURVIEW_CONFIGURATION, REPO_CONFIGURATION);

    private static final List<String> REPO_TYPES = List.of("FactoryGitHubConfiguration", "FactoryVSTSConfiguration");

    /** The spec's required ones. Azure was recorded to ask for the first two, in this order. */
    private static final List<String> REPO_REQUIRED =
            List.of("type", "accountName", "repositoryName", "collaborationBranch", "rootFolder");

    private FactoryProperties() {
    }

    /**
     * The properties of {@code body} a write stores. One that is null counts as not sent, and so does an empty
     * {@code encryption}.
     */
    static Map<String, Object> writable(Map<String, Object> body) {
        Map<String, Object> properties = new LinkedHashMap<>(ArmJson.cast(body.get("properties")));
        READ_ONLY.forEach(properties::remove);
        properties.values().removeIf(value -> value == null);
        if (isEmptyObject(properties.get(ENCRYPTION))) {
            properties.remove(ENCRYPTION);
        }
        return properties;
    }

    /** An empty {@code repoConfiguration} is taken but never answered. */
    static Map<String, Object> withoutEmptyRepo(Map<String, Object> properties) {
        if (isEmptyObject(properties.get(REPO_CONFIGURATION))) {
            properties.remove(REPO_CONFIGURATION);
        }
        return properties;
    }

    /** The refusal of properties that are not of their type, naming each of them. */
    static Optional<Response> unbound(Map<String, Object> body) {
        Map<String, Object> properties = ArmJson.cast(body.get("properties"));
        Map<String, String> errors = new LinkedHashMap<>();
        for (String name : OBJECTS) {
            shapeError("properties." + name, properties.get(name), errors);
        }
        // Only text outside the enum is refused: Azure takes a number and answers it.
        if (properties.get(PUBLIC_NETWORK_ACCESS) instanceof String access
                && !access.equalsIgnoreCase("Enabled") && !access.equalsIgnoreCase("Disabled")) {
            String path = "properties." + PUBLIC_NETWORK_ACCESS;
            errors.put(path, "Error converting value \"" + access + "\" to type "
                    + "'System.Nullable`1[Microsoft.ADF.Contract.PublicNetworkAccessOption]'. Path '" + path + "'.");
        }
        return errors.isEmpty() ? Optional.empty() : Optional.of(DataFactoryErrors.validation(errors));
    }

    /** The same refusal for the {@code repoConfiguration} of a {@code configureFactoryRepo} body. */
    static Optional<Response> unboundRepo(Object repo) {
        Map<String, String> errors = new LinkedHashMap<>();
        shapeError(REPO_CONFIGURATION, repo, errors);
        return errors.isEmpty() ? Optional.empty() : Optional.of(DataFactoryErrors.validation(errors));
    }

    private static void shapeError(String path, Object value, Map<String, String> errors) {
        if (value != null && !(value instanceof Map<?, ?>)) {
            errors.put(path, "Deserialized JSON type 'Newtonsoft.Json.Linq."
                    + (value instanceof List<?> ? "JArray" : "JValue") + "' is not compatible with expected type "
                    + "'Newtonsoft.Json.Linq.JObject'. Path '" + path + "'.");
        }
    }

    /**
     * The refusal of what the objects of {@code properties} hold, once {@link #unbound} has let them pass. Azure was
     * asked on a {@code PUT}; that a {@code PATCH} answers the same, and which object comes first, is inferred.
     */
    static Optional<Response> invalid(Map<String, Object> properties) {
        Optional<Response> refused = invalidGlobalParameters(object(properties, GLOBAL_PARAMETERS));
        if (refused.isEmpty() && !object(properties, REPO_CONFIGURATION).isEmpty()) {
            refused = invalidRepo(object(properties, REPO_CONFIGURATION));
        }
        if (refused.isEmpty()) {
            refused = invalidPurview(object(properties, PURVIEW_CONFIGURATION));
        }
        return refused.isPresent() ? refused : invalidEncryption(object(properties, ENCRYPTION));
    }

    private static Optional<Response> invalidGlobalParameters(Map<String, Object> parameters) {
        List<String> incomplete = new ArrayList<>();
        parameters.forEach((name, parameter) -> {
            if (!(parameter instanceof Map<?, ?> fields) || !(fields.get("type") instanceof String)
                    || !fields.containsKey("value")) {
                incomplete.add(name);
            }
        });
        // The separator between several names is inferred.
        return incomplete.isEmpty() ? Optional.empty()
                : Optional.of(DataFactoryErrors.error(400, "InvalidGlobalParameterFormat", "The following global "
                        + "parameters do not have \"type\" and \"value\" fields: " + String.join(", ", incomplete)));
    }

    /** The refusal of a repository configuration that lacks a property or holds one that is not text. */
    static Optional<Response> invalidRepo(Map<String, Object> repo) {
        for (String name : REPO_REQUIRED) {
            Object value = repo.get(name);
            if (value == null) {
                return Optional.of(DataFactoryErrors.error(400, "MissingRequiredProperty",
                        "Missing required property '" + name + "' on repoConfiguration"));
            }
            if (!(value instanceof String text) || "type".equals(name) && !REPO_TYPES.contains(text)) {
                return Optional.of(DataFactoryErrors.invalidPropertyValue(name));
            }
        }
        return Optional.empty();
    }

    private static Optional<Response> invalidPurview(Map<String, Object> purview) {
        Object id = purview.get("purviewResourceId");
        boolean valid = id == null || id instanceof String text && ArmResourceId.parse(text).isPresent();
        return valid ? Optional.empty() : Optional.of(DataFactoryErrors.invalidPropertyValue("purviewResourceId"));
    }

    /**
     * Azure answers an {@code identity} that is not an object like this. For a key that is not text it answers
     * {@code 500}, which is not copied. A missing vault address is taken.
     */
    private static Optional<Response> invalidEncryption(Map<String, Object> encryption) {
        for (String name : List.of("keyName", "vaultBaseUrl", "keyVersion")) {
            if (encryption.get(name) != null && !(encryption.get(name) instanceof String)) {
                return Optional.of(DataFactoryErrors.invalidEncryption(name));
            }
        }
        Object identity = encryption.get("identity");
        return identity == null || identity instanceof Map<?, ?> ? Optional.empty()
                : Optional.of(DataFactoryErrors.invalidEncryption("identity"));
    }

    private static Map<String, Object> object(Map<String, Object> properties, String name) {
        return ArmJson.cast(properties.get(name));
    }

    private static boolean isEmptyObject(Object value) {
        return value instanceof Map<?, ?> map && map.isEmpty();
    }
}
