package io.floci.az.services.vm;

import io.floci.az.core.AzureRequest;
import io.floci.az.core.arm.ArmErrors;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Virtual Machine Extension Images: the publishers of a location, their extension types, a type's versions and one
 * version, read-only. The catalogue is a snapshot of Azure's own for the publishers of common extensions
 * ({@code azure/vm-extension-images.json}), answered alike for every location. Names match in any casing, and an id
 * repeats the names as the request spelled them, both as Azure does.
 */
final class VmExtensionImages {

    private static final String RESOURCE = "azure/vm-extension-images.json";
    /**
     * The publishers of a location, or anything below one of them but its VM images, which are not served: the
     * location, then the rest of the path.
     */
    static final Pattern PATH = Pattern.compile("(?i:locations)/([^/?]+)/(?i:publishers)"
        + "(?!/[^/?]+/(?i:artifacttypes/vmimage)(?:[/?]|$))(?:/([^?]+?))?/?(?:[?].*)?");
    private static final Pattern IMAGE = Pattern.compile("([^/]+)/(?i:artifacttypes)/(?i:vmextension)/(?i:types)"
        + "(?:/([^/]+)/(?i:versions)(?:/([^/]+))?)?");
    private static final Pattern NAME_ORDER = Pattern.compile("name(?:\\s+(asc|desc))?");
    private static final Pattern NAME_FILTER = Pattern.compile(
        "(?:(startswith)\\(\\s*name\\s*,\\s*'([^']*)'\\s*\\)|name\\s+eq\\s+'([^']*)')");

    private VmExtensionImages() {
    }

    /**
     * @param location the location the request names
     * @param below    the path below {@code publishers}, or null for the publishers themselves
     */
    static Response handle(AzureRequest req, String method, String subscription, String location, String below) {
        if (!"GET".equals(method)) {
            return ArmErrors.error(405, "MethodNotAllowed", "Method not allowed");
        }
        String region = location.toLowerCase(Locale.ROOT);
        String publishersId = "/Subscriptions/" + subscription + "/Providers/Microsoft.Compute/Locations/" + region
            + "/Publishers";
        if (below == null) {
            return ok(entries(Snapshot.PUBLISHERS.keySet(), region, publishersId));
        }
        Matcher image = IMAGE.matcher(below);
        if (!image.matches()) {
            return badRequest("RequestUrlInvalid", "The request URL is not valid.");
        }
        Map<String, Map<String, Object>> types = Snapshot.PUBLISHERS.get(image.group(1));
        if (types == null) {
            return notFound("Publisher: " + image.group(1));
        }
        String typesId = publishersId + "/" + image.group(1) + "/ArtifactTypes/VMExtension/Types";
        String type = image.group(2);
        if (type == null) {
            return ok(entries(types.keySet(), region, typesId));
        }
        Map<String, Object> versions = types.get(type);
        String versionsId = typesId + "/" + type + "/Versions";
        String version = image.group(3);
        if (version == null) {
            return versions == null ? notFound("Artifact: extension.typename")
                : listVersions(req, versions, region, versionsId);
        }
        Object properties = versions == null ? null : versions.get(version);
        if (properties == null) {
            return notFound("Artifact: VMExtension");
        }
        Map<String, Object> answer = new LinkedHashMap<>();
        answer.put("properties", properties);
        answer.putAll(entry(version, region, versionsId));
        return ok(answer);
    }

    /** List Versions, the only one of the lists that applies {@code $filter}, {@code $orderby} and {@code $top}. */
    private static Response listVersions(AzureRequest req, Map<String, Object> versions, String region, String id) {
        List<String> names = new ArrayList<>(versions.keySet());
        String filter = req.queryParams().get("$filter");
        if (filter != null) {
            Matcher name = NAME_FILTER.matcher(filter.trim());
            if (!name.matches()) {
                return invalidQuery();
            }
            names.removeIf(v -> name.group(1) == null ? !v.equals(name.group(3)) : !v.startsWith(name.group(2)));
        }
        String order = req.queryParams().get("$orderby");
        if (order != null) {
            Matcher name = NAME_ORDER.matcher(order.trim());
            if (!name.matches()) {
                return invalidQuery();
            }
            if ("desc".equals(name.group(1))) {
                Collections.reverse(names);
            }
        }
        String top = req.queryParams().get("$top");
        if (top != null) {
            try {
                names = names.subList(0, Math.clamp(Integer.parseInt(top.trim()), 0, names.size()));
            } catch (NumberFormatException e) {
                return invalidQuery();
            }
        }
        return ok(entries(names, region, id));
    }

    private static List<Map<String, Object>> entries(Iterable<String> names, String region, String parentId) {
        List<Map<String, Object>> entries = new ArrayList<>();
        names.forEach(name -> entries.add(entry(name, region, parentId)));
        return entries;
    }

    private static Map<String, Object> entry(String name, String region, String parentId) {
        Map<String, Object> entry = new LinkedHashMap<>();
        entry.put("location", region);
        entry.put("name", name);
        entry.put("id", parentId + "/" + name);
        return entry;
    }

    private static Response ok(Object body) {
        return Response.ok(body).type(MediaType.APPLICATION_JSON).build();
    }

    private static Response notFound(String what) {
        return ArmErrors.error(404, "NotFound", what + " was not found.");
    }

    private static Response invalidQuery() {
        return ArmErrors.error(400, "BadRequest",
            "An error occurred while evaluating OData query. Verify that OData query syntax is valid.");
    }

    private static Response badRequest(String internalCode, String message) {
        Map<String, Object> error = new LinkedHashMap<>();
        error.put("innererror", Map.of("internalErrorCode", internalCode));
        error.put("code", "BadRequest");
        error.put("message", message);
        return Response.status(400).entity(Map.of("error", error)).type(MediaType.APPLICATION_JSON).build();
    }

    /** Lazy holder: the bundled file is read on first use, once. */
    private static final class Snapshot {

        /** Publisher, then type, then version in Azure's order, to the version's properties. */
        static final Map<String, Map<String, Map<String, Object>>> PUBLISHERS = load();

        private static Map<String, Map<String, Map<String, Object>>> load() {
            try (InputStream in = VmExtensionImages.class.getClassLoader().getResourceAsStream(RESOURCE)) {
                if (in == null) {
                    throw new IllegalStateException(RESOURCE + " is not on the classpath");
                }
                ObjectMapper mapper = new ObjectMapper();
                JsonNode root = mapper.readTree(in);
                List<Object> properties = new ArrayList<>();
                root.path("properties").forEach(node -> properties.add(mapper.convertValue(node, Object.class)));
                Map<String, Map<String, Map<String, Object>>> publishers = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
                root.path("publishers").properties().forEach(publisher -> {
                    Map<String, Map<String, Object>> types = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
                    publisher.getValue().properties().forEach(type -> {
                        Map<String, Object> versions = new LinkedHashMap<>();
                        type.getValue().properties().forEach(version ->
                            versions.put(version.getKey(), properties.get(version.getValue().intValue())));
                        types.put(type.getKey(), versions);
                    });
                    publishers.put(publisher.getKey(), types);
                });
                return publishers;
            } catch (IOException | JacksonException e) {
                throw new IllegalStateException("cannot read " + RESOURCE + ": " + e.getMessage(), e);
            }
        }
    }
}
