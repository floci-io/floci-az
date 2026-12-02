package io.floci.az.services.graph;

import io.floci.az.core.AzureRequest;
import io.floci.az.core.auth.BearerClaims;
import io.floci.az.services.entra.DirectoryEntitySet;
import io.floci.az.services.entra.DirectoryObject;
import io.floci.az.services.entra.GraphDirectoryStore;
import io.floci.az.services.entra.TokenIssuer;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.security.SecureRandom;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The Microsoft Graph {@code applications} slice: app registrations and their client secrets, held in
 * the {@link GraphDirectoryStore} the token endpoint reads. {@code GET /v1.0/applications} (with
 * {@code $filter=appId eq '...'}, {@code displayName eq '...'} or {@code startswith(...)}),
 * {@code GET /v1.0/applications(appId='...')}, {@code GET} / {@code PATCH} / {@code DELETE}
 * {@code /v1.0/applications/{id}}, {@code POST /v1.0/applications}, and the {@code addPassword} /
 * {@code removePassword} actions, and {@code owners} ({@code GET}, {@code POST owners/$ref},
 * {@code DELETE owners/{id}/$ref}): the caller the token names becomes the first owner on create, as Graph
 * makes the signed-in principal one, followed by the principals the body binds with {@code owners@odata.bind}.
 * A registration is the full Graph {@code application} object: a create
 * stores every writable property it is sent and an update replaces the properties it names and keeps
 * the rest, so clients that write {@code api}, {@code web}, {@code identifierUris} and the like read
 * them back as sent. A created registration gets a service principal too, so the emulator's token
 * endpoint and service-principal discovery know it. A secret is returned once, by {@code addPassword};
 * the store keeps only its hash.
 */
final class GraphApplications {

    static final Pattern BY_APP_ID = Pattern.compile("(?i)^applications\\(appId='([^']+)'\\)$");
    private static final Pattern FILTER_EQ = Pattern.compile("(?i)^\\s*(appId|displayName|id)\\s+eq\\s+'((?:[^']|'')*)'\\s*$");
    private static final Pattern FILTER_STARTS = Pattern.compile("(?i)^\\s*startswith\\((displayName|appId),\\s*'((?:[^']|'')*)'\\)\\s*$");
    /** Properties Graph computes; a request that writes one is refused. */
    private static final Set<String> READ_ONLY = Set.of("id", "appId", "createdDateTime", "deletedDateTime",
        "passwordCredentials", "publisherDomain", "applicationTemplateId", "disabledByMicrosoftStatus");
    /** The create body's binding of the {@code owners} navigation property: one {@code directoryObjects/{id}} URL per owner. */
    private static final String OWNERS_BIND = "owners@odata.bind";
    private static final String SECRET_ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789~._-";

    private final GraphDirectoryStore store;
    private final ObjectMapper mapper;
    private final SecureRandom random;
    private final String baseContext;
    private final String tenantId;

    /** {@code random} is the handler's, created at runtime: a native image must not carry a seeded generator in its heap. */
    GraphApplications(GraphDirectoryStore store, ObjectMapper mapper, SecureRandom random, String baseContext, String tenantId) {
        this.store = store;
        this.mapper = mapper;
        this.random = random;
        this.baseContext = baseContext;
        this.tenantId = tenantId;
    }

    /** Routes an {@code applications...} path; null when the path is not one. */
    Response handle(AzureRequest request, String[] segments) {
        String method = request.method().toUpperCase(Locale.ROOT);
        String head = segments[0];
        Matcher byAppId = BY_APP_ID.matcher(head);
        if (byAppId.matches()) {
            Optional<DirectoryObject> app = byAppId(byAppId.group(1));
            if (segments.length == 1) {
                return app.map(a -> method.equals("GET") ? json(application(a, true)) : methodNotAllowed())
                    .orElseGet(() -> notFound(byAppId.group(1)));
            }
            if (app.isEmpty()) {
                return notFound(byAppId.group(1));
            }
            if (segments[1].equalsIgnoreCase("owners")) {
                return owners(request, method, app.get(), segments, 1);
            }
            if (segments.length > 2) {
                return unknownSegment(segments[2]);
            }
            return action(request, method, app.get(), segments[1]);
        }
        if (!head.equalsIgnoreCase("applications")) {
            return null;
        }
        if (segments.length == 1) {
            return switch (method) {
                case "GET" -> list(request.queryParams().get("$filter"));
                case "POST" -> create(request);
                default -> methodNotAllowed();
            };
        }
        Optional<DirectoryObject> app = byObjectId(segments[1]).or(() -> byAppId(segments[1]));
        if (app.isEmpty()) {
            return notFound(segments[1]);
        }
        if (segments.length == 2) {
            return switch (method) {
                case "GET" -> json(application(app.get(), true));
                case "PATCH" -> patch(request, app.get());
                case "DELETE" -> delete(app.get());
                default -> methodNotAllowed();
            };
        }
        if (segments[2].equalsIgnoreCase("owners")) {
            return owners(request, method, app.get(), segments, 2);
        }
        if (segments.length > 3) {
            return unknownSegment(segments[3]);
        }
        return action(request, method, app.get(), segments[2]);
    }

    // ── Owners ──────────────────────────────────────────────────────────────────

    /** {@code owners} at {@code segments[at]}: the listing, {@code owners/$ref} to add, {@code owners/{id}/$ref} to remove. */
    private Response owners(AzureRequest request, String method, DirectoryObject app, String[] segments, int at) {
        int rest = segments.length - at;
        if (rest == 1) {
            return method.equals("GET") ? listOwners(app) : methodNotAllowed();
        }
        if (rest == 2 && segments[at + 1].equals("$ref")) {
            return method.equals("POST") ? addOwner(request, app) : methodNotAllowed();
        }
        if (rest == 3 && segments[at + 2].equals("$ref")) {
            return method.equals("DELETE") ? removeOwner(app, segments[at + 1]) : methodNotAllowed();
        }
        return unknownSegment(segments[Math.min(segments.length - 1, at + (rest == 2 ? 1 : 2))]);
    }

    private Response listOwners(DirectoryObject app) {
        List<Map<String, Object>> value = new ArrayList<>();
        for (String ownerId : store.links(tenantId, app.id(), GraphDirectoryStore.OWNERS)) {
            principal(ownerId).ifPresent(value::add);
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("@odata.context", baseContext + "$metadata#directoryObjects");
        body.put("value", value);
        return json(body);
    }

    private Response addOwner(AzureRequest request, DirectoryObject app) {
        Map<String, Object> body = readJson(request);
        if (body == null) {
            return graphError(400, "Request_BadRequest", "The request body is not valid JSON.");
        }
        String ownerId = body.get("@odata.id") instanceof String s ? lastSegment(s) : null;
        if (ownerId == null) {
            return graphError(400, "Request_BadRequest", "@odata.id is required.");
        }
        Optional<Map<String, Object>> principal = principal(ownerId);
        if (principal.isEmpty()) {
            return notFound(ownerId);
        }
        // The link holds the principal's own id, whatever casing the reference was written in.
        String canonicalId = String.valueOf(principal.get().get("id"));
        synchronized (store) {
            if (store.links(tenantId, app.id(), GraphDirectoryStore.OWNERS).stream().anyMatch(canonicalId::equalsIgnoreCase)) {
                return graphError(400, "Request_BadRequest",
                    "One or more added object references already exist for the following modified properties: 'owners'.");
            }
            store.addLink(tenantId, app.id(), GraphDirectoryStore.OWNERS, canonicalId);
        }
        return Response.status(204).build();
    }

    private Response removeOwner(DirectoryObject app, String ownerId) {
        synchronized (store) {
            Optional<String> owner = store.links(tenantId, app.id(), GraphDirectoryStore.OWNERS).stream()
                .filter(ownerId::equalsIgnoreCase).findFirst();
            if (owner.isEmpty()) {
                return notFound(ownerId);
            }
            store.removeLink(tenantId, app.id(), GraphDirectoryStore.OWNERS, owner.get());
        }
        return Response.status(204).build();
    }

    /** An object by id, which Graph compares without regard to the casing of the GUID. */
    private Optional<DirectoryObject> byId(DirectoryEntitySet set, String id) {
        return store.get(tenantId, set, id).or(() -> store.get(tenantId, set, id.toLowerCase(Locale.ROOT)));
    }

    /** A user or service principal of the tenant as a {@code directoryObject}, typed the way Graph lists owners. */
    private Optional<Map<String, Object>> principal(String id) {
        Optional<DirectoryObject> user = byId(DirectoryEntitySet.USERS, id);
        if (user.isPresent()) {
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("@odata.type", "#microsoft.graph.user");
            out.put("id", user.get().id());
            out.put("displayName", user.get().text("displayName"));
            out.put("userPrincipalName", user.get().text("userPrincipalName"));
            out.put("mail", user.get().text("mail"));
            return Optional.of(out);
        }
        return byId(DirectoryEntitySet.SERVICE_PRINCIPALS, id).map(sp -> {
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("@odata.type", "#microsoft.graph.servicePrincipal");
            out.put("id", sp.id());
            out.put("appId", sp.text("appId"));
            out.put("displayName", sp.text("displayName"));
            return out;
        });
    }

    /** The trailing id of an {@code @odata.id}, which points at real Graph's {@code directoryObjects/{id}}. */
    private static String lastSegment(String odataId) {
        String trimmed = odataId.endsWith("/") ? odataId.substring(0, odataId.length() - 1) : odataId;
        String id = trimmed.substring(trimmed.lastIndexOf('/') + 1);
        return id.isBlank() ? null : id;
    }

    private Response unknownSegment(String segment) {
        return graphError(400, "Request_BadRequest", "Resource not found for the segment '" + segment + "'.");
    }

    private Response action(AzureRequest request, String method, DirectoryObject app, String action) {
        if (!method.equals("POST")) {
            return methodNotAllowed();
        }
        return switch (action.toLowerCase(Locale.ROOT)) {
            case "addpassword" -> addPassword(request, app);
            case "removepassword" -> removePassword(request, app);
            default -> graphError(400, "Request_BadRequest", "Unsupported action '" + action + "' on applications.");
        };
    }

    private Optional<DirectoryObject> byAppId(String appId) {
        return store.findByAlternateKey(tenantId, DirectoryEntitySet.APPLICATIONS, "appId", appId);
    }

    private Optional<DirectoryObject> byObjectId(String id) {
        return store.get(tenantId, DirectoryEntitySet.APPLICATIONS, id);
    }

    private Response list(String filter) {
        boolean filtered = filter != null && !filter.isBlank();
        if (filtered && !FILTER_EQ.matcher(filter).matches() && !FILTER_STARTS.matcher(filter).matches()) {
            return graphError(400, "Request_BadRequest", "Unsupported or invalid $filter: '" + filter + "'.");
        }
        List<Map<String, Object>> value = new ArrayList<>();
        for (DirectoryObject app : store.list(tenantId, DirectoryEntitySet.APPLICATIONS)) {
            if (!filtered || matches(app, filter)) {
                value.add(application(app, false));
            }
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("@odata.context", baseContext + "$metadata#applications");
        body.put("value", value);
        return json(body);
    }

    private static boolean matches(DirectoryObject app, String filter) {
        Matcher eq = FILTER_EQ.matcher(filter);
        if (eq.matches()) {
            String value = eq.group(2).replace("''", "'");
            return switch (eq.group(1).toLowerCase(Locale.ROOT)) {
                case "appid" -> value.equalsIgnoreCase(app.text("appId"));
                case "id" -> value.equalsIgnoreCase(app.id());
                default -> app.text("displayName") != null && app.text("displayName").equalsIgnoreCase(value);
            };
        }
        Matcher starts = FILTER_STARTS.matcher(filter);
        if (starts.matches()) {
            String value = starts.group(2).replace("''", "'").toLowerCase(Locale.ROOT);
            String subject = starts.group(1).equalsIgnoreCase("appId") ? app.text("appId") : app.text("displayName");
            return subject != null && subject.toLowerCase(Locale.ROOT).startsWith(value);
        }
        return false;
    }

    private Response create(AzureRequest request) {
        Map<String, Object> body = readJson(request);
        if (body == null) {
            return graphError(400, "Request_BadRequest", "The request body is not valid JSON.");
        }
        Object displayName = body.get("displayName");
        if (!(displayName instanceof String name) || name.isBlank()) {
            return graphError(400, "Request_BadRequest", "A displayName is required to create an application.");
        }
        Optional<String> readOnly = readOnlyProperty(body);
        if (readOnly.isPresent()) {
            return graphError(400, "Request_BadRequest", "Property '" + readOnly.get() + "' is read-only and cannot be set.");
        }
        Object bound = body.get(OWNERS_BIND);
        if (bound != null && !(bound instanceof List<?> references && references.stream().allMatch(String.class::isInstance))) {
            return graphError(400, "Request_BadRequest", OWNERS_BIND + " must be an array of object references.");
        }
        // The principal the token names owns what it registers, as Graph makes the signed-in principal the first owner;
        // the references the body binds follow it, each once and under the principal's own id.
        List<String> owners = new ArrayList<>();
        String caller = BearerClaims.of(request).oid();
        if (caller != null) {
            principal(caller).ifPresent(p -> owners.add(String.valueOf(p.get("id"))));
        }
        for (Object reference : bound instanceof List<?> references ? references : List.of()) {
            String ownerId = lastSegment((String) reference);
            Optional<Map<String, Object>> principal = ownerId == null ? Optional.empty() : principal(ownerId);
            if (principal.isEmpty()) {
                return notFound(ownerId == null ? (String) reference : ownerId);
            }
            String canonicalId = String.valueOf(principal.get().get("id"));
            if (owners.stream().noneMatch(canonicalId::equalsIgnoreCase)) {
                owners.add(canonicalId);
            }
        }
        String appId = UUID.randomUUID().toString();
        String objectId = UUID.randomUUID().toString();
        DirectoryObject app = GraphDirectoryStore.application(tenantId, objectId, appId, name, List.of());
        writeProperties(app.props(), body);
        synchronized (store) {
            store.put(app);
            store.put(GraphDirectoryStore.servicePrincipal(tenantId, TokenIssuer.deterministicGuid("sp:" + appId), appId, name));
            for (String owner : owners) {
                store.addLink(tenantId, objectId, GraphDirectoryStore.OWNERS, owner);
            }
        }
        return Response.status(201).entity(write(application(app, true))).type(MediaType.APPLICATION_JSON).build();
    }

    private Response patch(AzureRequest request, DirectoryObject app) {
        Map<String, Object> body = readJson(request);
        if (body == null) {
            return graphError(400, "Request_BadRequest", "The request body is not valid JSON.");
        }
        if (body.containsKey("displayName") && !(body.get("displayName") instanceof String s && !s.isBlank())) {
            return graphError(400, "Request_BadRequest", "displayName must be a non-empty string.");
        }
        Optional<String> readOnly = readOnlyProperty(body);
        if (readOnly.isPresent()) {
            return graphError(400, "Request_BadRequest", "Property '" + readOnly.get() + "' is read-only and cannot be set.");
        }
        // Graph semantics: the properties named are replaced, the rest of the object is kept.
        Optional<DirectoryObject> updated = update(app.id(), current -> writeProperties(current, body));
        return updated.isEmpty() ? notFound(app.id()) : Response.status(204).build();
    }

    private Response addPassword(AzureRequest request, DirectoryObject app) {
        Map<String, Object> body = readJson(request);
        if (body == null) {
            return graphError(400, "Request_BadRequest", "The request body is not valid JSON.");
        }
        Object credentialNode = body.get("passwordCredential");
        if (credentialNode != null && !(credentialNode instanceof Map<?, ?>)) {
            return graphError(400, "Request_BadRequest", "passwordCredential must be an object.");
        }
        Map<String, Object> given = credentialNode instanceof Map<?, ?> m ? castMap(m) : Map.of();
        // Defaults stand in for omitted values only; a value that is supplied must be valid.
        if (given.containsKey("displayName") && given.get("displayName") != null && !(given.get("displayName") instanceof String)) {
            return graphError(400, "Request_BadRequest", "displayName must be a string.");
        }
        Instant start;
        Instant end;
        try {
            start = suppliedInstant(given, "startDateTime", Instant.now());
            end = suppliedInstant(given, "endDateTime", start.plus(730, ChronoUnit.DAYS));
        } catch (IllegalArgumentException e) {
            return graphError(400, "Request_BadRequest", "startDateTime and endDateTime must be ISO 8601 date-times.");
        }
        if (!end.isAfter(start)) {
            return graphError(400, "Request_BadRequest", "endDateTime must be after startDateTime.");
        }
        String secret = randomSecret();
        ObjectNode credential = mapper.createObjectNode();
        credential.put("keyId", UUID.randomUUID().toString());
        credential.put("hint", secret.substring(0, 3));
        credential.put("displayName", given.get("displayName") instanceof String d ? d : null);
        credential.put("startDateTime", start.toString());
        credential.put("endDateTime", end.toString());
        credential.put(GraphDirectoryStore.SECRET_TEXT, secret); // hashed by the store on write
        Optional<DirectoryObject> updated = update(app.id(), current -> credentials(current).add(credential));
        if (updated.isEmpty()) {
            return notFound(app.id());
        }
        Map<String, Object> response = passwordCredential(credential);
        response.put("secretText", secret);
        response.put("@odata.context", baseContext + "$metadata#microsoft.graph.passwordCredential");
        return json(response);
    }

    private Response removePassword(AzureRequest request, DirectoryObject app) {
        Map<String, Object> body = readJson(request);
        if (body == null || !(body.get("keyId") instanceof String keyId)) {
            return graphError(400, "Request_BadRequest", "A keyId is required.");
        }
        boolean[] removed = {false};
        Optional<DirectoryObject> updated = update(app.id(), current -> {
            ArrayNode credentials = credentials(current);
            for (int i = credentials.size() - 1; i >= 0; i--) {
                if (keyId.equalsIgnoreCase(textOrNull(credentials.get(i), "keyId"))) {
                    credentials.remove(i);
                    removed[0] = true;
                }
            }
        });
        if (updated.isEmpty()) {
            return notFound(app.id());
        }
        if (!removed[0]) {
            return graphError(404, "Request_ResourceNotFound", "No password credential found with key id '" + keyId + "'.");
        }
        return Response.status(204).build();
    }

    private Response delete(DirectoryObject app) {
        synchronized (store) {
            store.delete(tenantId, DirectoryEntitySet.APPLICATIONS, app.id()); // drops its owner links too
            store.findByAlternateKey(tenantId, DirectoryEntitySet.SERVICE_PRINCIPALS, "appId", app.text("appId"))
                .ifPresent(sp -> store.delete(tenantId, DirectoryEntitySet.SERVICE_PRINCIPALS, sp.id()));
        }
        return Response.status(204).build();
    }

    /**
     * Re-reads the application and writes it back with {@code change} applied to a copy of its properties,
     * under the store's lock so that overlapping changes compose; empty when the app no longer exists.
     */
    private Optional<DirectoryObject> update(String id, Consumer<ObjectNode> change) {
        synchronized (store) {
            Optional<DirectoryObject> current = byObjectId(id);
            if (current.isEmpty()) {
                return Optional.empty();
            }
            ObjectNode props = current.get().props().deepCopy();
            change.accept(props);
            DirectoryObject updated = new DirectoryObject(current.get().id(), current.get().tenantId(),
                current.get().entitySet(), props, current.get().created());
            store.put(updated);
            return Optional.of(updated);
        }
    }

    private static Optional<String> readOnlyProperty(Map<String, Object> body) {
        return body.keySet().stream().filter(READ_ONLY::contains).findFirst();
    }

    /**
     * Writes every property of {@code body} onto {@code props}, a null clearing it. OData annotations, on the
     * object ({@code @odata.type}) or on a property ({@code owners@odata.bind}), are not properties.
     */
    private void writeProperties(ObjectNode props, Map<String, Object> body) {
        for (Map.Entry<String, Object> entry : body.entrySet()) {
            String key = entry.getKey();
            if (key.indexOf('@') >= 0 || READ_ONLY.contains(key)) {
                continue;
            }
            if (entry.getValue() == null) {
                props.remove(key);
            } else {
                props.set(key, mapper.valueToTree(entry.getValue()));
            }
        }
    }

    private static ArrayNode credentials(ObjectNode props) {
        JsonNode existing = props.get(GraphDirectoryStore.PASSWORD_CREDENTIALS);
        if (existing instanceof ArrayNode array) {
            return array;
        }
        return props.putArray(GraphDirectoryStore.PASSWORD_CREDENTIALS);
    }

    // ── Shapes ──────────────────────────────────────────────────────────────────

    /**
     * The Graph {@code application} resource: Graph's defaults for a new registration, overlaid with every
     * property the registration was written with; {@code secretText} is never returned here.
     */
    Map<String, Object> application(DirectoryObject app, boolean withContext) {
        Map<String, Object> body = new LinkedHashMap<>();
        if (withContext) {
            body.put("@odata.context", baseContext + "$metadata#applications/$entity");
        }
        body.put("id", app.id());
        body.put("deletedDateTime", null);
        body.put("appId", app.text("appId"));
        body.put("displayName", app.text("displayName"));
        body.put("createdDateTime", app.created() == null ? null : app.created().toString());
        body.put("signInAudience", "AzureADMyOrg");
        body.put("identifierUris", List.of());
        Map<String, Object> api = new LinkedHashMap<>();
        api.put("acceptMappedClaims", null);
        api.put("knownClientApplications", List.of());
        api.put("requestedAccessTokenVersion", null);
        api.put("oauth2PermissionScopes", List.of());
        api.put("preAuthorizedApplications", List.of());
        body.put("api", api);
        Map<String, Object> web = new LinkedHashMap<>();
        web.put("homePageUrl", null);
        web.put("logoutUrl", null);
        web.put("redirectUris", List.of());
        web.put("implicitGrantSettings", Map.of("enableAccessTokenIssuance", false, "enableIdTokenIssuance", false));
        body.put("web", web);
        body.put("spa", Map.of("redirectUris", List.of()));
        body.put("publicClient", Map.of("redirectUris", List.of()));
        body.put("requiredResourceAccess", List.of());
        body.put("keyCredentials", List.of());
        body.put("tags", List.of());
        body.put("notes", null);
        app.props().properties().iterator().forEachRemaining(field -> {
            if (!field.getKey().equals(GraphDirectoryStore.PASSWORD_CREDENTIALS)) {
                body.put(field.getKey(), mapper.convertValue(field.getValue(), Object.class));
            }
        });
        List<Map<String, Object>> credentials = new ArrayList<>();
        for (JsonNode credential : app.props().path(GraphDirectoryStore.PASSWORD_CREDENTIALS)) {
            credentials.add(passwordCredential(credential));
        }
        body.put("passwordCredentials", credentials);
        return body;
    }

    private static Map<String, Object> passwordCredential(JsonNode credential) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("customKeyIdentifier", null);
        out.put("displayName", textOrNull(credential, "displayName"));
        out.put("endDateTime", textOrNull(credential, "endDateTime"));
        out.put("hint", textOrNull(credential, "hint"));
        out.put("keyId", textOrNull(credential, "keyId"));
        out.put("secretText", null);
        out.put("startDateTime", textOrNull(credential, "startDateTime"));
        return out;
    }

    private static String textOrNull(JsonNode node, String property) {
        return node != null && node.hasNonNull(property) ? node.get(property).asString() : null;
    }

    private String randomSecret() {
        StringBuilder sb = new StringBuilder(40);
        for (int i = 0; i < 40; i++) {
            sb.append(SECRET_ALPHABET.charAt(random.nextInt(SECRET_ALPHABET.length())));
        }
        return sb.toString();
    }

    /** The supplied date-time under {@code key}, {@code fallback} when absent or null; anything else is an error. */
    private static Instant suppliedInstant(Map<String, Object> given, String key, Instant fallback) {
        Object value = given.get(key);
        if (value == null) {
            return fallback;
        }
        Instant parsed = value instanceof String s ? parseInstant(s) : null;
        if (parsed == null) {
            throw new IllegalArgumentException(key);
        }
        return parsed;
    }

    private static Instant parseInstant(String text) {
        try {
            return Instant.parse(text);
        } catch (RuntimeException e) {
            try {
                return OffsetDateTime.parse(text).toInstant();
            } catch (RuntimeException ignored) {
                return null;
            }
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> castMap(Map<?, ?> map) {
        return (Map<String, Object>) map;
    }

    private Map<String, Object> readJson(AzureRequest request) {
        try {
            byte[] bytes = request.bodyStream() == null ? new byte[0] : request.bodyStream().readAllBytes();
            if (bytes.length == 0) {
                return Map.of();
            }
            Object parsed = mapper.readValue(bytes, Object.class);
            return parsed instanceof Map<?, ?> map ? castMap(map) : null;
        } catch (JacksonException | IOException e) {
            return null;
        }
    }

    private Response json(Object body) {
        return Response.ok(write(body)).type(MediaType.APPLICATION_JSON).build();
    }

    private String write(Object body) {
        try {
            return mapper.writeValueAsString(body);
        } catch (JacksonException e) {
            throw new IllegalStateException(e);
        }
    }

    private Response notFound(String id) {
        return graphError(404, "Request_ResourceNotFound",
            "Resource '" + id + "' does not exist or one of its queried reference-property objects are not present.");
    }

    private Response methodNotAllowed() {
        return Response.status(405).build();
    }

    private Response graphError(int status, String code, String message) {
        Map<String, Object> error = new LinkedHashMap<>();
        error.put("code", code);
        error.put("message", message);
        error.put("innerError", Map.of("date", Instant.now().toString(), "request-id", UUID.randomUUID().toString(),
            "client-request-id", UUID.randomUUID().toString()));
        return Response.status(status).entity(write(Map.of("error", error))).type(MediaType.APPLICATION_JSON).build();
    }
}
