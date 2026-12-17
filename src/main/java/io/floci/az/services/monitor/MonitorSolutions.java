package io.floci.az.services.monitor;

import io.floci.az.config.EmulatorConfig;
import io.floci.az.core.AzureRequest;
import io.floci.az.core.RequestUrls;
import io.floci.az.core.arm.ArmErrors;
import io.floci.az.core.arm.ArmJson;
import io.floci.az.core.arm.ArmResourceId;
import io.floci.az.core.arm.ArmResourceStore;
import io.floci.az.core.arm.ArmResources;
import io.floci.az.core.arm.ArmScope;
import io.floci.az.services.monitor.MonitorModels.MonitorResource;
import io.floci.core.storage.StorageFactory;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;

import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * {@code Microsoft.OperationsManagement/solutions} (2015-11-01-preview, the version azurerm calls): Log Analytics
 * solutions as ARM documents. A solution names a workspace in its own resource group and region; nothing is installed
 * in the workspace. Every answer is the one Azure gave for the same request, except where a comment says otherwise.
 *
 * <p>A gallery solution, whose product is {@code OMSGallery/<type>}, must be named {@code <type>(<workspace>)}, and
 * its plan is answered as Azure rewrites it: named after the type and the workspace's own name, and published by
 * {@code Microsoft}. Azure also refuses a gallery type it does not offer and answers a type in its gallery's
 * spelling; the emulator has no gallery, so it accepts any type and answers the product's spelling.</p>
 */
class MonitorSolutions {

    static final String NAMESPACE = "Microsoft.OperationsManagement";
    static final String TYPE = NAMESPACE + "/solutions";

    private static final Pattern SOLUTION_PATTERN = Pattern.compile(
        "(subscriptions/[^/]+/resourceGroups/[^/]+/providers/Microsoft\\.OperationsManagement/solutions/[^/?]+)"
            + "/?(?:\\?.*)?",
        Pattern.CASE_INSENSITIVE);
    /** A gallery solution's name, {@code <type>(<workspace>)}. */
    private static final Pattern GALLERY_NAME = Pattern.compile("([^()]+)\\(([^()]+)\\)");
    private static final String GALLERY = "OMSGallery/";
    private static final String PUBLISHER = "Microsoft";
    /** How Azure writes {@code creationTime} and {@code lastModifiedTime}: an HTTP date. */
    private static final DateTimeFormatter HTTP_DATE = DateTimeFormatter.ofPattern("EEE, dd MMM yyyy HH:mm:ss 'GMT'",
        Locale.ENGLISH);
    private static final String PLAN = "plan";
    private static final String PROPERTIES = "properties";
    private static final String TAGS = "tags";
    private static final String WORKSPACE_ID = "workspaceResourceId";
    private static final String WORKSPACE_TARGET = PROPERTIES + "." + WORKSPACE_ID;
    private static final String PROMOTION_CODE = "promotionCode";
    /** The plan members Azure requires to be neither null nor empty, in the order it names them. */
    private static final List<String> PLAN_MEMBERS = List.of("product", "name", "publisher");
    /**
     * The plan ARM was sent for a solution, kept beside the stored document and never answered: ARM refuses a
     * replacement whose plan differs from it, even where the provider answers the plan rewritten.
     */
    private static final String SENT_PLAN = "floci-sentPlan";
    private static final String NOT_NULL = "The value supplied for property must not be null.";
    private static final String NOT_EMPTY = "The value supplied for property must not be null nor empty.";

    private final ArmResourceStore<Map<String, Object>> solutions;
    private final Function<ArmResourceId, Optional<MonitorResource>> workspaces;
    private final EmulatorConfig config;

    /**
     * @param workspaces the workspace an id names, when there is one
     */
    MonitorSolutions(StorageFactory factory, EmulatorConfig config,
                     Function<ArmResourceId, Optional<MonitorResource>> workspaces) {
        this.solutions = ArmResourceStore.create(factory, "monitor", TYPE, documentType(),
            document -> String.valueOf(document.get("id")), key -> false);
        this.workspaces = workspaces;
        this.config = config;
    }

    Response handle(AzureRequest req, String path, String method) {
        Matcher m = SOLUTION_PATTERN.matcher(path);
        if (!m.matches()) {
            return ArmErrors.notFound("Resource not found: " + path);
        }
        ArmResourceId id = ArmResourceId.parse("/" + m.group(1)).orElseThrow();
        return switch (method) {
            case "PUT" -> put(req, id);
            case "GET" -> solutions.get(id).map(stored -> ok(200, stored.value())).orElseGet(() -> notFound(id));
            case "PATCH" -> patch(req, id);
            case "DELETE" -> delete(id);
            default -> Response.status(405).build();
        };
    }

    /**
     * {@code Solutions_CreateOrUpdate}: 201 with the finished solution when it is created, 200 when it replaces one.
     * Azure answers a create with {@code provisioningState} {@code Succeeded} at once, as here, and with a
     * {@code Location} header naming the solution itself; a replacement carries none.
     */
    private synchronized Response put(AzureRequest req, ArmResourceId id) {
        Map<String, Object> body;
        try {
            body = ArmJson.parseBodyStrict(req);
        } catch (ArmJson.InvalidBodyException e) {
            return invalidContent("The request content was invalid and could not be deserialized.");
        }
        Response refused = malformed(body);
        if (refused != null) {
            return refused;
        }
        if (!(body.get("location") instanceof String location) || location.isBlank()) {
            return ArmErrors.error(400, "LocationRequired", "The location property is required for this definition.");
        }
        if (body.get("name") instanceof String sentName && !sentName.equalsIgnoreCase(id.name())) {
            return ArmErrors.error(400, "MismatchingResourceName", "The provided resource name '" + sentName
                + "' did not match the name in the Url '" + id.name() + "'.");
        }
        Optional<ArmResourceStore.Stored<Map<String, Object>>> existing = solutions.get(id);
        if (existing.isPresent()) {
            refused = refusedChange(existing.get(), location, body);
            if (refused != null) {
                return refused;
            }
        }
        refused = invalidMembers(body);
        if (refused != null) {
            return refused;
        }
        Map<String, Object> properties = ArmJson.cast(body.get(PROPERTIES));
        Map<String, Object> sentPlan = ArmJson.cast(body.get(PLAN));
        String workspaceId = text(properties.get(WORKSPACE_ID));
        ArmResourceId workspaceRef = ArmResourceId.parse(workspaceId).orElseThrow();
        // Azure answers a workspace in another subscription the same way, whatever its group is named.
        if (!workspaceRef.subscriptionId().equalsIgnoreCase(id.subscriptionId())
                || !workspaceRef.resourceGroup().equalsIgnoreCase(id.resourceGroup())) {
            return providerError("InvalidParameter", "Solution resource and the associated Workspace must be in the "
                + "same resource group.", WORKSPACE_TARGET);
        }
        Optional<MonitorResource> workspace = workspaces.apply(workspaceRef)
            .filter(found -> normalised(found.location()).equals(normalised(location)));
        if (workspace.isEmpty()) {
            return providerError("LinkedResourceNotFound", "Linked Workspace '" + workspaceId + "' was not found in "
                + "location '" + normalised(location) + "'.", null);
        }
        Map<String, Object> plan = new LinkedHashMap<>();
        refused = galleryRefused(id, sentPlan, workspace.get(), plan);
        if (refused != null) {
            return refused;
        }
        Map<String, Object> previous = existing.map(ArmResourceStore.Stored::value).orElse(null);
        Map<String, Object> stored = solutions.put(document(id, location, body, plan, properties, previous)).value();
        if (previous != null) {
            return ok(200, stored);
        }
        String apiVersion = req.queryParams().get("api-version");
        return Response.fromResponse(ok(201, stored))
            .header("Location", RequestUrls.resolveBaseUrl(req, config) + id.id()
                + (apiVersion == null || apiVersion.isBlank() ? "" : "?api-version=" + apiVersion))
            .build();
    }

    /**
     * ARM's refusal of a replacement in another location ({@code 409 InvalidResourceLocation}) or with another plan
     * than it was sent for the solution ({@code 400 CannotUpdatePlan}), comparing the plan's members without case.
     */
    private static Response refusedChange(ArmResourceStore.Stored<Map<String, Object>> existing, String location,
                                          Map<String, Object> body) {
        Map<String, Object> solution = existing.value();
        String storedLocation = String.valueOf(solution.get("location"));
        if (!normalised(storedLocation).equals(normalised(location))) {
            return ArmErrors.error(409, "InvalidResourceLocation", "The resource '" + solution.get("name")
                + "' already exists in location '" + storedLocation + "' in resource group '"
                + existing.id().resourceGroup() + "'. A resource with the same name cannot be created in location '"
                + location + "'. Please select a new resource name.");
        }
        Map<String, Object> was = solution.get(SENT_PLAN) instanceof Map<?, ?> plan ? ArmJson.cast(plan) : Map.of();
        Map<String, Object> sent = body.get(PLAN) instanceof Map<?, ?> plan ? ArmJson.cast(plan) : Map.of();
        for (String member : List.of("name", "publisher", PROMOTION_CODE, "product")) {
            String before = text(was.get(member));
            String after = text(sent.get(member));
            if (before == null ? after != null : !before.equalsIgnoreCase(after)) {
                return ArmErrors.error(400, "CannotUpdatePlan", "Resource plan can not be changed for Resource id: '"
                    + existing.id().id() + "'");
            }
        }
        return null;
    }

    /**
     * The provider's refusal of a body missing what it needs, naming every problem: the properties and their
     * workspace id, then the plan and each of its members. A {@code promotionCode} may be empty, but not absent.
     */
    private static Response invalidMembers(Map<String, Object> body) {
        List<Map<String, Object>> problems = new ArrayList<>();
        if (!(body.get(PROPERTIES) instanceof Map<?, ?>)) {
            problems.add(problem(NOT_NULL, PROPERTIES));
        }
        Map<String, Object> properties = body.get(PROPERTIES) instanceof Map<?, ?> sent ? ArmJson.cast(sent) : Map.of();
        String workspaceId = text(properties.get(WORKSPACE_ID));
        if (workspaceId == null || workspaceId.isEmpty()) {
            problems.add(problem(NOT_EMPTY, WORKSPACE_TARGET));
        }
        if (!isWorkspaceId(workspaceId)) {
            problems.add(problem("The value supplied is not a valid Workspace resource Id.", WORKSPACE_TARGET));
        }
        if (!(body.get(PLAN) instanceof Map<?, ?>)) {
            problems.add(problem(NOT_NULL, PLAN));
        }
        Map<String, Object> plan = body.get(PLAN) instanceof Map<?, ?> sent ? ArmJson.cast(sent) : Map.of();
        for (String member : PLAN_MEMBERS) {
            String value = text(plan.get(member));
            if (value == null || value.isEmpty()) {
                problems.add(problem(NOT_EMPTY, PLAN + "." + member));
            }
        }
        if (text(plan.get(PROMOTION_CODE)) == null) {
            problems.add(problem(NOT_NULL, PLAN + "." + PROMOTION_CODE));
        }
        if (problems.isEmpty()) {
            return null;
        }
        if (problems.size() == 1) {
            Map<String, Object> only = problems.getFirst();
            return providerError(String.valueOf(only.get("code")), String.valueOf(only.get("message")),
                String.valueOf(only.get("target")));
        }
        Map<String, Object> error = new LinkedHashMap<>();
        error.put("code", "InvalidInput");
        error.put("message", "One or more errors occurred." + operationId());
        error.put("details", problems);
        return Response.status(400).entity(Map.of("error", error)).type(MediaType.APPLICATION_JSON).build();
    }

    /** Whether a value is the id of a Log Analytics workspace. */
    private static boolean isWorkspaceId(String value) {
        return value != null && ArmResourceId.parse(value)
            .filter(id -> id.subscriptionId() != null && id.resourceGroup() != null && id.name() != null)
            .filter(id -> MonitorHandler.WORKSPACE_TYPE.equalsIgnoreCase(id.typePath()))
            .isPresent();
    }

    /**
     * The provider's refusal of a gallery solution's name or product, or null, in which case {@code plan} is filled
     * in with the plan to answer: for a gallery solution the one Azure rewrites, for any other the plan as sent.
     * Azure checks the workspace before these, so a solution naming a missing workspace is refused for that first.
     */
    private static Response galleryRefused(ArmResourceId id, Map<String, Object> sent, MonitorResource workspace,
                                           Map<String, Object> plan) {
        String product = text(sent.get("product"));
        if (!product.regionMatches(true, 0, GALLERY, 0, GALLERY.length())) {
            for (String member : List.of("name", "publisher", PROMOTION_CODE, "product")) {
                plan.put(member, text(sent.get(member)));
            }
            return null;
        }
        String type = product.substring(GALLERY.length());
        Matcher name = GALLERY_NAME.matcher(id.name());
        if (!name.matches()) {
            return providerError("InvalidParameter", "Solution product name cannot start with 'OMSGallery/' as it is "
                + "reserved for Microsoft first party solutions.", "plan.product");
        }
        if (!name.group(1).equalsIgnoreCase(type)) {
            return providerError("InvalidParameter", "Invalid property value for 'plan.product'. For first party "
                + "solution, the product has to be OMSGallery/solutionType, in this product must be 'OMSGallery/"
                + name.group(1) + "'.", "plan.product");
        }
        if (!name.group(2).equalsIgnoreCase(workspace.name())) {
            return providerError("InvalidParameter", "Resource name is invalid. For first party solutions, the "
                + "solution name has to be convention of solutionType(workspaceName), in this case name must be '"
                + type + "(" + workspace.name() + ")'.", null);
        }
        plan.put("name", type + "(" + workspace.name() + ")");
        plan.put("publisher", PUBLISHER);
        plan.put(PROMOTION_CODE, text(sent.get(PROMOTION_CODE)));
        plan.put("product", GALLERY + type);
        return null;
    }

    /**
     * {@code Solutions_Update}: a {@code SolutionPatch} changes only the tags; tags sent as null are cleared, as on
     * Azure. Any other member is ignored.
     */
    private synchronized Response patch(AzureRequest req, ArmResourceId id) {
        Map<String, Object> body;
        try {
            body = ArmJson.parseBodyStrict(req);
        } catch (ArmJson.InvalidBodyException e) {
            return invalidContent("The request content was invalid and could not be deserialized.");
        }
        Response refused = malformedTags(body);
        if (refused != null) {
            return refused;
        }
        Optional<ArmResourceStore.Stored<Map<String, Object>>> current = solutions.get(id);
        if (current.isEmpty()) {
            return notFound(id);
        }
        Map<String, Object> solution = new LinkedHashMap<>(current.get().value());
        if (body.containsKey(TAGS)) {
            solution.put(TAGS, tags(body.get(TAGS)));
        }
        Map<String, Object> properties = new LinkedHashMap<>(ArmJson.cast(solution.get(PROPERTIES)));
        properties.put("lastModifiedTime", now());
        solution.put(PROPERTIES, properties);
        return ok(200, solutions.put(solution).value());
    }

    /** {@code Solutions_Delete}: 200 when a solution was deleted, 204 when there was none. */
    private synchronized Response delete(ArmResourceId id) {
        return solutions.delete(id).isPresent() ? Response.ok().build() : Response.noContent().build();
    }

    /**
     * ARM's refusal of a body it cannot read: a {@code plan}, {@code properties} or {@code tags} that is not an object,
     * a plan with no {@code name}, a string member sent as an object or array, and a location that is not a string.
     */
    private static Response malformed(Map<String, Object> body) {
        for (String member : List.of(PLAN, PROPERTIES)) {
            if (body.get(member) != null && !(body.get(member) instanceof Map<?, ?>)) {
                return invalidContent("The request content was invalid and could not be deserialized: 'The property '"
                    + member + "' must be an object.'.");
            }
        }
        Response tags = malformedTags(body);
        if (tags != null) {
            return tags;
        }
        if (body.get("location") != null && !(body.get("location") instanceof String)) {
            return invalidContent("The request content was invalid and could not be deserialized: 'The property "
                + "'location' must be a string.'.");
        }
        if (body.get(PLAN) instanceof Map<?, ?> plan) {
            if (!plan.containsKey("name")) {
                return invalidContent("The request content was invalid and could not be deserialized: 'Required "
                    + "property 'name' not found in JSON. Path 'plan'.'.");
            }
            for (String member : List.of("name", "publisher", PROMOTION_CODE, "product")) {
                Response notText = notText(plan.get(member), PLAN + "." + member);
                if (notText != null) {
                    return notText;
                }
            }
        }
        if (body.get(PROPERTIES) instanceof Map<?, ?> properties) {
            return notText(properties.get(WORKSPACE_ID), WORKSPACE_TARGET);
        }
        return null;
    }

    /** ARM's refusal of tags that are not an object, or of a tag whose value is an object or array. */
    private static Response malformedTags(Map<String, Object> body) {
        Object tags = body.get(TAGS);
        if (tags != null && !(tags instanceof Map<?, ?>)) {
            return invalidContent("The request content was invalid and could not be deserialized: 'Error converting "
                + "value " + tags + " to type 'Microsoft.WindowsAzure.ResourceStack.Common.Core.Definitions.Resources."
                + "TagsDictionary'. Path 'tags'.'.");
        }
        if (tags instanceof Map<?, ?> map) {
            for (Map.Entry<?, ?> tag : map.entrySet()) {
                Response notText = notText(tag.getValue(), String.valueOf(tag.getKey()));
                if (notText != null) {
                    return notText;
                }
            }
        }
        return null;
    }

    /** ARM's refusal of an object or array where it reads a string, as Json.NET words it, or null. */
    private static Response notText(Object value, String path) {
        String token = value instanceof Map<?, ?> ? "StartObject" : value instanceof List<?> ? "StartArray" : null;
        return token == null ? null : invalidContent("The request content was invalid and could not be deserialized: "
            + "'Error reading string. Unexpected token: " + token + ". Path '" + path + "'.'.");
    }

    /**
     * The stored solution, its members in the order Azure answers them. A replacement keeps the solution's
     * {@code creationTime}, and renames it to the URL's spelling of its name, as Azure does. Azure answers
     * {@code containedResources} empty whatever is sent, and
     * {@code referencedResources} only when it is sent.
     */
    private static Map<String, Object> document(ArmResourceId id, String location, Map<String, Object> body,
                                                Map<String, Object> plan, Map<String, Object> sent,
                                                Map<String, Object> previous) {
        String now = now();
        Map<String, Object> properties = new LinkedHashMap<>();
        properties.put(WORKSPACE_ID, text(sent.get(WORKSPACE_ID)));
        properties.put("provisioningState", "Succeeded");
        properties.put("creationTime", previous != null
            ? ArmJson.cast(previous.get(PROPERTIES)).get("creationTime") : now);
        properties.put("lastModifiedTime", now);
        properties.put("containedResources", List.of());
        if (sent.get("referencedResources") instanceof List<?> referenced) {
            properties.put("referencedResources", referenced);
        }
        properties.put("workbookTemplates", List.of());

        Map<String, Object> solution = new LinkedHashMap<>();
        solution.put(PLAN, plan);
        solution.put(PROPERTIES, properties);
        solution.put("location", location);
        solution.put(TAGS, tags(body.get(TAGS)));
        solution.put("id", id.id());
        solution.put("name", id.name());
        solution.put("type", TYPE);
        solution.put(SENT_PLAN, new LinkedHashMap<>(ArmJson.cast(body.get(PLAN))));
        return solution;
    }

    /** Tags as Azure stores them: every value a string, {@code {}} when none are sent. */
    private static Map<String, Object> tags(Object sent) {
        Map<String, Object> tags = new LinkedHashMap<>();
        if (sent instanceof Map<?, ?> map) {
            map.forEach((key, value) -> tags.put(String.valueOf(key), text(value)));
        }
        return tags;
    }

    /** A value Json.NET reads as a string: a string, or a number or boolean in JSON's spelling; else null. */
    private static String text(Object value) {
        return switch (value) {
            case String string -> string;
            case Number number -> number.toString();
            case Boolean flag -> flag.toString();
            case null, default -> null;
        };
    }

    /** A location as ARM compares it: lower case without spaces. */
    private static String normalised(String location) {
        return location == null ? "" : location.replace(" ", "").toLowerCase(Locale.ROOT);
    }

    private static String now() {
        return HTTP_DATE.format(ZonedDateTime.now(ZoneOffset.UTC));
    }

    List<Map<String, Object>> list(ArmScope scope) {
        return solutions.list(scope).stream().map(stored -> view(stored.value())).toList();
    }

    List<Map<String, Object>> indexEntries(ArmScope scope) {
        return list(scope).stream().map(ArmResources::indexEntry).toList();
    }

    synchronized void clear() {
        solutions.clear();
    }

    /** A stored solution as it is answered: without the plan ARM was sent. */
    private static Map<String, Object> view(Map<String, Object> stored) {
        Map<String, Object> solution = new LinkedHashMap<>(stored);
        solution.remove(SENT_PLAN);
        return solution;
    }

    private static Response ok(int status, Map<String, Object> solution) {
        return Response.status(status).entity(view(solution)).type(MediaType.APPLICATION_JSON).build();
    }

    private static Response notFound(ArmResourceId id) {
        return ArmErrors.notFound("The Resource '" + TYPE + "/" + id.name() + "' under resource group '"
            + id.resourceGroup() + "' was not found. For more details please go to https://aka.ms/ARMResourceNotFoundFix");
    }

    private static Response invalidContent(String message) {
        return ArmErrors.error(400, "InvalidRequestContent", message);
    }

    /** One problem of a body the provider names, as it appears in an {@code InvalidInput}'s details. */
    private static Map<String, Object> problem(String message, String target) {
        Map<String, Object> problem = new LinkedHashMap<>();
        problem.put("code", "InvalidParameter");
        problem.put("message", message);
        problem.put("target", target);
        return problem;
    }

    /** The provider's error: its message ends with the operation id Azure gives it, and names a target if any. */
    private static Response providerError(String code, String message, String target) {
        Map<String, Object> error = new LinkedHashMap<>();
        error.put("code", code);
        error.put("message", message + operationId());
        if (target != null) {
            error.put("target", target);
        }
        return Response.status(400).entity(Map.of("error", error)).type(MediaType.APPLICATION_JSON).build();
    }

    /** The {@code Operation Id} the provider appends to its messages: 32 hex digits, new for every request. */
    private static String operationId() {
        return " Operation Id: '" + UUID.randomUUID().toString().replace("-", "") + "'";
    }

    @SuppressWarnings("unchecked")
    private static Class<Map<String, Object>> documentType() {
        return (Class<Map<String, Object>>) (Class<?>) Map.class;
    }
}
