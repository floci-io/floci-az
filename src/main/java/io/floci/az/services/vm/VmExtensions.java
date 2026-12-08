package io.floci.az.services.vm;

import io.floci.az.core.AzureRequest;
import io.floci.az.core.arm.ArmErrors;
import io.floci.az.core.arm.ArmJson;
import io.floci.az.core.arm.ArmResourceId;
import io.floci.az.core.arm.ArmResourceStore;
import io.floci.core.storage.StorageFactory;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * {@code Microsoft.Compute/virtualMachines/extensions} (2024-03-01): VM extensions as ARM documents under their VM.
 * No extension handler runs, whether or not the VM has a backing container, so every extension is
 * {@code Succeeded}. A write answers synchronously with the extension, as a mocked VM does, and the client's
 * poller reads {@code provisioningState} from it.
 *
 * <p>{@link VmHandler} calls every method under the VM's lock, so an extension write and a delete of its VM never
 * interleave.</p>
 */
class VmExtensions {

    static final String TYPE = "Microsoft.Compute/virtualMachines/extensions";

    /** The string members of {@code VirtualMachineExtensionProperties}. */
    private static final List<String> STRING_MEMBERS = List.of("forceUpdateTag", "publisher", "type",
        "typeHandlerVersion");
    /** Its boolean members. */
    private static final List<String> BOOLEAN_MEMBERS = List.of("autoUpgradeMinorVersion", "enableAutomaticUpgrade",
        "suppressFailures");
    /** Its members that are JSON objects. */
    private static final List<String> OBJECT_MEMBERS = List.of("settings", "protectedSettings",
        "protectedSettingsFromKeyVault");
    /** Read-only members a client may echo back; the emulator sets or omits them itself. */
    private static final List<String> READ_ONLY = List.of("provisioningState", "instanceView");
    private static final String PROTECTED_SETTINGS = "protectedSettings";
    private static final String KEY_VAULT_SETTINGS = "protectedSettingsFromKeyVault";
    /**
     * Kept on a stored extension, never answered: whether it was given inline {@code protectedSettings}. The settings
     * themselves are not kept, but a PATCH must still see that the extension has them.
     */
    private static final String INLINE_MARKER = "_inlineProtectedSettings";

    private final ArmResourceStore<Map<String, Object>> extensions;

    VmExtensions(StorageFactory factory) {
        this.extensions = ArmResourceStore.create(factory, "vm-extensions", TYPE, documentType(),
            document -> String.valueOf(document.get("id")), key -> false);
    }

    /**
     * One extensions request on the VM {@code vmId}.
     *
     * @param vm        the VM, or null when there is none
     * @param extension the extension's name, or null for the collection
     */
    Response handle(AzureRequest req, String method, ArmResourceId vmId, VmModels.VirtualMachine vm,
                    String extension) {
        if (extension == null) {
            if (!"GET".equals(method)) {
                return ArmErrors.error(405, "MethodNotAllowed", "Method not allowed");
            }
            return vm == null ? parentNotFound(vmId) : ok(Map.of("value", list(vmId)));
        }
        ArmResourceId id = extensionId(vmId, extension);
        if (vm == null) {
            return parentNotFound(vmId);
        }
        return switch (method) {
            case "PUT" -> put(req, id, vm);
            case "GET" -> extensions.get(id).map(stored -> ok(view(stored.value()))).orElseGet(() -> notFound(id));
            case "PATCH" -> patch(req, id);
            case "DELETE" -> delete(id);
            default -> ArmErrors.error(405, "MethodNotAllowed", "Method not allowed");
        };
    }

    /**
     * {@code VirtualMachineExtensions_CreateOrUpdate}: 201 for a new extension and 200 for a replaced one. The
     * location is the one sent, or the VM's when none is.
     */
    private Response put(AzureRequest req, ArmResourceId id, VmModels.VirtualMachine vm) {
        Map<String, Object> body;
        try {
            body = ArmJson.parseBodyStrict(req);
        } catch (ArmJson.InvalidBodyException e) {
            return invalidContent();
        }
        Response malformed = malformed(body);
        if (malformed != null) {
            return malformed;
        }
        Map<String, Object> properties = properties(body);
        boolean inline = properties.get(PROTECTED_SETTINGS) != null;
        Response invalid = validate(properties, inline);
        if (invalid != null) {
            return invalid;
        }
        String location = body.get("location") instanceof String sent && !sent.isBlank() ? sent : vm.getLocation();
        ArmResourceStore.Written<Map<String, Object>> written = extensions.createOrUpdate(id, existing -> document(
            existing.map(stored -> String.valueOf(stored.get("id"))).orElse(id.id()),
            existing.map(stored -> String.valueOf(stored.get("name"))).orElse(id.name()),
            location, tags(body), properties, inline));
        return Response.status(written.created() ? 201 : 200).entity(view(written.stored().value()))
            .type(MediaType.APPLICATION_JSON).build();
    }

    /**
     * {@code VirtualMachineExtensions_Update}: the members a {@code VirtualMachineExtensionUpdate} sends replace the
     * stored ones, and {@code tags}, when sent, replaces the tags. An invalid result leaves the extension as it was.
     * Inline {@code protectedSettings} the extension already has count as kept, so a PATCH cannot add a Key Vault
     * reference beside them, as it cannot add them beside a stored reference; a PUT switches between the two.
     */
    private Response patch(AzureRequest req, ArmResourceId id) {
        Map<String, Object> body;
        try {
            body = ArmJson.parseBodyStrict(req);
        } catch (ArmJson.InvalidBodyException e) {
            return invalidContent();
        }
        Response malformed = malformed(body);
        if (malformed != null) {
            return malformed;
        }
        Optional<ArmResourceStore.Stored<Map<String, Object>>> current = extensions.get(id);
        if (current.isEmpty()) {
            return notFound(id);
        }
        Map<String, Object> existing = current.get().value();
        Map<String, Object> sent = properties(body);
        Map<String, Object> merged = new LinkedHashMap<>(ArmJson.cast(existing.get("properties")));
        merged.putAll(sent);
        boolean inline = sent.containsKey(PROTECTED_SETTINGS) ? sent.get(PROTECTED_SETTINGS) != null
            : Boolean.TRUE.equals(existing.get(INLINE_MARKER));
        Response invalid = validate(merged, inline);
        if (invalid != null) {
            return invalid;
        }
        Map<String, Object> sentTags = tags(body);
        return ok(view(extensions.put(document(String.valueOf(existing.get("id")),
            String.valueOf(existing.get("name")), String.valueOf(existing.get("location")),
            sentTags != null ? sentTags : existingTags(existing), merged, inline)).value()));
    }

    /** {@code VirtualMachineExtensions_Delete}: 200 when an extension was deleted, 204 when there was none. */
    private Response delete(ArmResourceId id) {
        return extensions.delete(id).isPresent() ? Response.ok().build() : Response.noContent().build();
    }

    /** {@code VirtualMachineExtensions_List}: the VM's extensions. */
    private List<Map<String, Object>> list(ArmResourceId vmId) {
        return extensions.under(vmId).stream().map(stored -> view(stored.value())).toList();
    }

    /** Removes the extensions of a deleted VM, as Azure deletes a VM's extensions with it. */
    void deleteAll(ArmResourceId vmId) {
        extensions.under(vmId).forEach(stored -> extensions.delete(stored.id()));
    }

    void clear() {
        extensions.clear();
    }

    /** A 400 when {@code properties} or {@code tags} is sent but is not an object, or a tag is not a string. */
    private static Response malformed(Map<String, Object> body) {
        for (String member : List.of("properties", "tags")) {
            Object value = body.get(member);
            if (value != null && !(value instanceof Map<?, ?>)) {
                return invalidContent("The property '" + member + "' must be an object.");
            }
        }
        if (body.get("tags") instanceof Map<?, ?> tags && !tags.values().stream().allMatch(String.class::isInstance)) {
            return invalidContent("Every value of 'tags' must be a string.");
        }
        if (body.get("location") != null && !(body.get("location") instanceof String)) {
            return invalidContent("The property 'location' must be a string.");
        }
        return null;
    }

    /**
     * A 400 for the first member that does not have its {@code VirtualMachineExtensionProperties} type, or null.
     * {@code protectedSettingsFromKeyVault} needs its required {@code secretUrl} and {@code sourceVault}, and an
     * extension carries it or {@code protectedSettings}, not both.
     */
    private static Response validate(Map<String, Object> properties, boolean hasProtectedSettings) {
        for (String member : STRING_MEMBERS) {
            if (properties.get(member) != null && !(properties.get(member) instanceof String)) {
                return invalidContent("The property '" + member + "' must be a string.");
            }
        }
        for (String member : BOOLEAN_MEMBERS) {
            if (properties.get(member) != null && !(properties.get(member) instanceof Boolean)) {
                return invalidContent("The property '" + member + "' must be true or false.");
            }
        }
        for (String member : OBJECT_MEMBERS) {
            if (properties.get(member) != null && !(properties.get(member) instanceof Map<?, ?>)) {
                return invalidContent("The property '" + member + "' must be an object.");
            }
        }
        Object after = properties.get("provisionAfterExtensions");
        if (after != null && !(after instanceof List<?> names && names.stream().allMatch(String.class::isInstance))) {
            return invalidContent("The property 'provisionAfterExtensions' must be an array of extension names.");
        }
        if (properties.get(KEY_VAULT_SETTINGS) instanceof Map<?, ?> reference) {
            if (!(reference.get("secretUrl") instanceof String url) || url.isBlank()) {
                return invalidParameter("The property '" + KEY_VAULT_SETTINGS + ".secretUrl' is required.");
            }
            if (!(reference.get("sourceVault") instanceof Map<?, ?> vault) || !(vault.get("id") instanceof String)) {
                return invalidParameter("The property '" + KEY_VAULT_SETTINGS + ".sourceVault.id' is required.");
            }
            if (hasProtectedSettings) {
                return invalidParameter("An extension carries either '" + PROTECTED_SETTINGS + "' or '"
                    + KEY_VAULT_SETTINGS + "', not both.");
            }
        }
        return null;
    }

    /**
     * The stored extension. {@code protectedSettings} is dropped: Azure never returns it, and no reader of the
     * emulator needs it, so it is not kept; only the fact that it was sent is. The read-only members are the
     * emulator's own.
     */
    private static Map<String, Object> document(String id, String name, String location, Map<String, Object> tags,
                                                Map<String, Object> sent, boolean inline) {
        Map<String, Object> properties = new LinkedHashMap<>(sent);
        properties.remove(PROTECTED_SETTINGS);
        READ_ONLY.forEach(properties::remove);
        properties.put("provisioningState", "Succeeded");

        Map<String, Object> extension = new LinkedHashMap<>();
        extension.put("id", id);
        extension.put("name", name);
        extension.put("type", TYPE);
        extension.put("location", location);
        if (tags != null) {
            extension.put("tags", tags);
        }
        extension.put("properties", properties);
        if (inline) {
            extension.put(INLINE_MARKER, true);
        }
        return extension;
    }

    /** A stored extension as ARM answers it, without the emulator's own marker. */
    private static Map<String, Object> view(Map<String, Object> stored) {
        if (!stored.containsKey(INLINE_MARKER)) {
            return stored;
        }
        Map<String, Object> extension = new LinkedHashMap<>(stored);
        extension.remove(INLINE_MARKER);
        return extension;
    }

    private static ArmResourceId extensionId(ArmResourceId vmId, String extension) {
        return ArmResourceId.parse(vmId.id() + "/extensions/" + extension).orElseThrow();
    }

    private static Map<String, Object> properties(Map<String, Object> body) {
        return body.get("properties") instanceof Map<?, ?> ? new LinkedHashMap<>(ArmJson.cast(body.get("properties")))
            : new LinkedHashMap<>();
    }

    /** The tags a request carries, or null when it carries none. */
    private static Map<String, Object> tags(Map<String, Object> body) {
        return body.get("tags") instanceof Map<?, ?> ? new LinkedHashMap<>(ArmJson.cast(body.get("tags"))) : null;
    }

    private static Map<String, Object> existingTags(Map<String, Object> extension) {
        return extension.get("tags") instanceof Map<?, ?> ? ArmJson.cast(extension.get("tags")) : null;
    }

    private static Response ok(Map<String, Object> body) {
        return Response.ok(body).type(MediaType.APPLICATION_JSON).build();
    }

    private static Response notFound(ArmResourceId id) {
        return ArmErrors.notFound("The Resource '" + TYPE + "/" + id.name() + "' under resource group '"
            + id.resourceGroup() + "' was not found. For more details please go to https://aka.ms/ARMResourceNotFoundFix");
    }

    private static Response parentNotFound(ArmResourceId vmId) {
        return ArmErrors.error(404, "ParentResourceNotFound", "Failed to perform the operation on resource(s) of"
            + " type 'virtualMachines/extensions', because the parent resource '" + vmId.id()
            + "' could not be found.");
    }

    private static Response invalidContent() {
        return invalidContent("The request content was invalid and could not be deserialized.");
    }

    private static Response invalidContent(String message) {
        return ArmErrors.error(400, "InvalidRequestContent", message);
    }

    private static Response invalidParameter(String message) {
        return ArmErrors.error(400, "InvalidParameter", message);
    }

    @SuppressWarnings("unchecked")
    private static Class<Map<String, Object>> documentType() {
        return (Class<Map<String, Object>>) (Class<?>) Map.class;
    }
}
