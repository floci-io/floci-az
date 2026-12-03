package io.floci.az.services.deployments;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.UnaryOperator;

/**
 * An ARM template (the {@code properties.template} of a deployment), read and checked once before anything is
 * evaluated: its parameters, variables, resources and outputs.
 *
 * <p>A child declared inside its parent's {@code resources} is read as a top-level resource carrying its parent's type
 * and name ({@link #flatten}). What floci-az does not serve is refused at validation with {@code InvalidTemplate},
 * never skipped.
 *
 * <p>A {@code languageVersion} 2.x template ({@code resource-declaration.md}, "Use symbolic name") declares
 * {@code resources} as an object keyed by symbolic name, and can declare {@code existing} resources, which are read and
 * never deployed. Its nested deployments default to the {@code inner} scope and refuse {@code outer}
 * ({@code linked-templates.md}). {@code definitions} are read only to resolve a {@code $ref} to its type: floci-az
 * does not enforce the aggregate constraints of a user-defined type.
 *
 * User-defined {@code functions} are read into {@link UserFunctions}. A nested deployment ({@code Microsoft.Resources/deployments}, which a Bicep module
 * compiles to) carries its template inline or links to it. A resource {@code copy} loop needs a {@code name} and a {@code count}; its {@code mode} is
 * {@code parallel} or {@code serial}, and a {@code batchSize} is at least 1.
 *
 * @param template   the template as sent, for {@code exportTemplate}
 * @param parameters the declared parameters, by name in declaration order; names compare case-insensitively
 * @param variables  the {@code variables} object, unevaluated
 * @param resources  the resources, in template order
 * @param outputs    the {@code outputs} object, unevaluated
 * @param functions  the user-defined functions of its {@code functions} section
 * @param symbolic   true for a {@code languageVersion} 2.x template
 */
public record DeploymentTemplate(ObjectNode template, Map<String, Parameter> parameters, ObjectNode variables,
                                 List<Resource> resources, ObjectNode outputs, UserFunctions functions,
                                 boolean symbolic) {

    /** Azure's code for every template validation and evaluation error. */
    public static final String INVALID_TEMPLATE = "InvalidTemplate";

    /** The prefix Azure gives a template validation message ("Resolve invalid template errors"). */
    public static final String VALIDATION_FAILED = "Deployment template validation failed: ";

    private static final Set<String> PARAMETER_TYPES =
        Set.of("string", "securestring", "int", "bool", "object", "secureobject", "array");

    private static final String NESTED_DEPLOYMENT = "Microsoft.Resources/deployments";

    /**
     * One declared parameter.
     *
     * @param name          the name as declared
     * @param type          the declared type, lowercase ({@code string}, {@code securestring}, {@code int}, ...)
     * @param defaultValue  the {@code defaultValue}, unevaluated, or null
     * @param allowedValues the {@code allowedValues}, or null
     * @param nullable      true when the value may be {@code null} or omitted ({@code definitions.md})
     */
    public record Parameter(String name, String type, JsonNode defaultValue, ArrayNode allowedValues,
                            boolean nullable) {

        public Parameter(String name, String type, JsonNode defaultValue, ArrayNode allowedValues) {
            this(name, type, defaultValue, allowedValues, false);
        }

        /** A {@code securestring} or {@code secureObject}, whose value is never echoed back. */
        public boolean secure() {
            return type.startsWith("secure");
        }
    }

    /**
     * One resource, as the template declares it, unevaluated.
     *
     * @param index      its position in {@code resources}
     * @param definition the resource object
     * @param symbol     its symbolic name, or null
     * @param existing   true for a resource declared {@code existing}, which is read and never deployed
     */
    public record Resource(int index, ObjectNode definition, String symbol, boolean existing) {

        public Resource(int index, ObjectNode definition) {
            this(index, definition, null, false);
        }
    }

    public DeploymentTemplate {
        parameters = Collections.unmodifiableMap(new LinkedHashMap<>(parameters));
        resources = List.copyOf(resources);
    }

    /** The declared parameter named {@code name}, compared case-insensitively, or null. */
    public Parameter parameter(String name) {
        for (Parameter parameter : parameters.values()) {
            if (parameter.name().equalsIgnoreCase(name)) {
                return parameter;
            }
        }
        return null;
    }

    /** Reads and checks {@code template}; everything Phase 1 does not serve is an {@code InvalidTemplate}. */
    public static DeploymentTemplate parse(JsonNode template) {
        if (!(template instanceof ObjectNode object)) {
            throw invalid("The template must be a JSON object.");
        }
        boolean symbolic = object.path("languageVersion").asString("").startsWith("2.");
        JsonNode resources = object.path("resources");
        if (resources.isObject() && !symbolic) {
            throw invalid("The template 'resources' is an object, which needs a 'languageVersion' of 2.0 or newer.");
        }
        if (symbolic && resources.isArray() && !resources.isEmpty()) {
            throw invalid("A template with 'languageVersion' 2.0 or newer declares 'resources' as an object keyed "
                + "by symbolic name.");
        }
        if (!resources.isMissingNode() && !resources.isArray() && !resources.isObject()) {
            throw invalid("The template 'resources' must be an array.");
        }
        UnaryOperator<JsonNode> types = symbolic ? declared -> resolveRef(object, declared, new HashSet<>())
            : UnaryOperator.identity();
        return new DeploymentTemplate(object, parameters(object.path("parameters"), types),
            objectOrEmpty(object.path("variables"), "variables"),
            resources.isObject() ? symbolicResources((ObjectNode) resources) : resources(resources),
            outputs(objectOrEmpty(object.path("outputs"), "outputs"), symbolic, types),
            UserFunctions.parse(object.path("functions"), types, symbolic), symbolic);
    }

    /**
     * {@code declared} with the {@code $ref} it carries replaced by what that points at, its own properties winning,
     * so a user-defined type reads as its underlying {@code type}. Anything without a {@code $ref} is itself.
     */
    private static JsonNode resolveRef(ObjectNode template, JsonNode declared, Set<String> followed) {
        if (!(declared instanceof ObjectNode object) || !object.path("$ref").isString()) {
            return declared;
        }
        String ref = object.get("$ref").asString();
        if (!ref.startsWith("#/") || !followed.add(ref)) {
            throw invalid("The template type reference '" + ref + "' is not valid.");
        }
        JsonNode target = template.at(ref.substring(1));
        if (!target.isObject()) {
            throw invalid("The template type reference '" + ref + "' does not resolve to a definition.");
        }
        ObjectNode resolved = ((ObjectNode) resolveRef(template, target, followed)).deepCopy();
        object.properties().forEach(field -> {
            if (!field.getKey().equals("$ref")) {
                resolved.set(field.getKey(), field.getValue());
            }
        });
        return resolved;
    }

    /** The outputs to evaluate: in a 2.x template, a copy with each output's {@code $ref} resolved to its type. */
    private static ObjectNode outputs(ObjectNode declared, boolean symbolic, UnaryOperator<JsonNode> types) {
        if (!symbolic) {
            return declared;
        }
        ObjectNode outputs = JsonNodeFactory.instance.objectNode();
        declared.properties().forEach(field -> outputs.set(field.getKey(), types.apply(field.getValue())));
        return outputs;
    }

    /** A declared type, lowercase, when it is one ARM accepts for a parameter or an output; null otherwise. */
    static String declaredType(JsonNode type) {
        String lower = type.asString("").toLowerCase(Locale.ROOT);
        return PARAMETER_TYPES.contains(lower) ? lower : null;
    }

    private static Map<String, Parameter> parameters(JsonNode declared, UnaryOperator<JsonNode> types) {
        Map<String, Parameter> parameters = new LinkedHashMap<>();
        if (declared.isMissingNode() || declared.isNull()) {
            return parameters;
        }
        if (!declared.isObject()) {
            throw invalid("The template 'parameters' must be an object.");
        }
        Iterator<Map.Entry<String, JsonNode>> fields = declared.properties().iterator();
        while (fields.hasNext()) {
            Map.Entry<String, JsonNode> field = fields.next();
            JsonNode definition = types.apply(field.getValue());
            String type = declaredType(definition.path("type"));
            if (type == null) {
                throw invalid("The template parameter '" + field.getKey() + "' has an invalid type '"
                    + definition.path("type").asString("") + "'.");
            }
            JsonNode allowed = definition.path("allowedValues");
            parameters.put(field.getKey().toLowerCase(Locale.ROOT), new Parameter(field.getKey(), type,
                definition.has("defaultValue") ? definition.get("defaultValue") : null,
                allowed.isArray() ? (ArrayNode) allowed : null, definition.path("nullable").asBoolean(false)));
        }
        return parameters;
    }

    /** The resources of an object-form {@code resources}, each keyed by its symbolic name. */
    private static List<Resource> symbolicResources(ObjectNode declared) {
        List<Resource> resources = new ArrayList<>();
        for (Map.Entry<String, JsonNode> field : declared.properties()) {
            String symbol = field.getKey();
            List<ObjectNode> flat = new ArrayList<>();
            flatten(field.getValue(), null, "'" + symbol + "'", flat);
            for (int i = 0; i < flat.size(); i++) {
                ObjectNode definition = flat.get(i);
                boolean existing = i == 0 && isExisting(definition);
                if (isNestedDeployment(definition) && !existing) {
                    useInnerScope(definition, symbol);
                }
                resources.add(new Resource(resources.size(), definition, i == 0 ? symbol : null, existing));
            }
        }
        return resources;
    }

    /** A 2.x nested deployment evaluates in the {@code inner} scope by default, and {@code outer} is blocked. */
    private static void useInnerScope(ObjectNode definition, String symbol) {
        JsonNode options = definition.path("properties").path("expressionEvaluationOptions");
        if (options.path("scope").asString("inner").equalsIgnoreCase("outer")) {
            throw invalid("The nested deployment '" + symbol + "' uses the 'outer' expression evaluation scope, "
                + "which 'languageVersion' 2.0 or newer blocks.");
        }
        if (definition.path("properties") instanceof ObjectNode properties) {
            properties.putObject("expressionEvaluationOptions").put("scope", "inner");
        }
    }

    private static List<Resource> resources(JsonNode declared) {
        List<ObjectNode> flat = new ArrayList<>();
        if (declared.isMissingNode()) {
            return List.of();
        }
        for (int i = 0; i < declared.size(); i++) {
            flatten(declared.get(i), null, "at index " + i, flat);
        }
        List<Resource> resources = new ArrayList<>();
        for (int i = 0; i < flat.size(); i++) {
            resources.add(new Resource(i, flat.get(i)));
        }
        return resources;
    }

    /**
     * Checks one declared resource and appends it, then its nested children, to {@code flat}. A child declared in
     * its parent's {@code resources} ({@code child-resource-name-type.md}, "Within parent resource") writes its type
     * and name as one segment each; it is appended as a top-level resource whose type and name carry the parent's,
     * right after the parent, so template order still creates the parent first. As Azure, a nested child does not
     * depend on its parent unless its {@code dependsOn} says so.
     */
    private static void flatten(JsonNode declared, ObjectNode parent, String where, List<ObjectNode> flat) {
        if (!(declared instanceof ObjectNode resource)) {
            throw invalid("The template resource " + where + " must be an object.");
        }
        for (String required : List.of("type", "apiVersion", "name")) {
            if (!resource.path(required).isString()) {
                throw invalid("The template resource " + where + " is missing its '" + required + "'.");
            }
        }
        ObjectNode flattened = parent == null ? resource.deepCopy() : asTopLevel(resource, parent);
        JsonNode nested = flattened.remove("resources");
        String name = flattened.get("name").asString();
        if (flattened.has("copy")) {
            checkCopy(flattened);
        }
        if (ArmResourcePath.segments(flattened.get("type").asString()).size() > 2
                && flattened.path("properties").path("copy").isArray()) {
            throw invalid("The resource '" + name + "' uses a property copy loop, which is only allowed on a "
                + "top-level resource.");
        }
        // An existing deployment is only read, for its outputs, so it carries no template to check.
        if (isNestedDeployment(flattened) && !(parent == null && isExisting(flattened))) {
            checkNestedDeployment(flattened, name);
        }
        flat.add(flattened);
        if (nested == null || nested.isEmpty()) {
            return;
        }
        if (!nested.isArray()) {
            throw invalid("The 'resources' of resource '" + name + "' must be an array.");
        }
        if (flattened.has("copy")) {
            throw invalid("The resource '" + name + "' has a copy loop and nested child resources; declare the "
                + "children outside the parent, with the parent's name in theirs.");
        }
        for (int i = 0; i < nested.size(); i++) {
            flatten(nested.get(i), flattened, "nested at index " + i + " of '" + name + "'", flat);
        }
    }

    /** A nested child as a top-level resource: its type and name prefixed with its parent's. */
    private static ObjectNode asTopLevel(ObjectNode child, ObjectNode parent) {
        if (child.has("copy")) {
            throw invalid("The nested resource '" + child.get("name").asString() + "' has a copy loop; declare it "
                + "outside its parent to repeat it.");
        }
        ObjectNode flattened = child.deepCopy();
        String type = child.get("type").asString();
        if (ArmResourcePath.segments(type).size() == 1) {
            flattened.put("type", ArmResourcePath.normalizedType(parent.get("type").asString()) + "/" + type);
            flattened.put("name", joined(parent.get("name").asString(), child.get("name").asString()));
        }
        return flattened;
    }

    /**
     * {@code parent + "/" + child} as a template value: plain text when both are, else one {@code concat}
     * expression, so a name built from {@code parameters()} still evaluates.
     */
    static String joined(String parent, String child) {
        if (!ExpressionParser.isExpression(parent) && !ExpressionParser.isExpression(child)) {
            return ExpressionParser.unescape(parent) + "/" + ExpressionParser.unescape(child);
        }
        return "[concat(" + argument(parent) + ", '/', " + argument(child) + ")]";
    }

    /** A template value as an argument of an expression: an expression's body, or a quoted literal. */
    private static String argument(String value) {
        if (ExpressionParser.isExpression(value)) {
            return value.substring(1, value.length() - 1);
        }
        return "'" + ExpressionParser.unescape(value).replace("'", "''") + "'";
    }

    /** True for a resource declared {@code existing}, which a 2.x template reads and never deploys. */
    private static boolean isExisting(ObjectNode resource) {
        return resource.path("existing").asBoolean(false);
    }

    /** True for a nested deployment ({@code Microsoft.Resources/deployments}), which a Bicep module compiles to. */
    static boolean isNestedDeployment(ObjectNode resource) {
        return ArmResourcePath.normalizedType(resource.path("type").asString()).equalsIgnoreCase(NESTED_DEPLOYMENT);
    }

    /** A nested deployment carries its template inline, or links to it with {@code templateLink}. */
    private static void checkNestedDeployment(ObjectNode resource, String name) {
        JsonNode properties = resource.path("properties");
        if (!properties.path("template").isObject() && !properties.path("templateLink").isObject()) {
            throw invalid("The nested deployment '" + name + "' has neither a 'template' nor a 'templateLink'.");
        }
        String scope = properties.path("expressionEvaluationOptions").path("scope").asString("outer");
        if (!scope.equalsIgnoreCase("outer") && !scope.equalsIgnoreCase("inner")) {
            throw invalid("The nested deployment '" + name + "' has an invalid expression evaluation scope '"
                + scope + "': it is 'inner' or 'outer'.");
        }
    }

    /** A resource copy loop's shape; its count is checked once it is evaluated. */
    private static void checkCopy(ObjectNode resource) {
        JsonNode copy = resource.get("copy");
        String name = resource.get("name").asString();
        if (!copy.isObject() || !copy.path("name").isString() || !copy.has("count")) {
            throw invalid("The copy loop of resource '" + name + "' needs a 'name' and a 'count'.");
        }
        String mode = copy.path("mode").asString("parallel");
        if (!mode.equalsIgnoreCase("parallel") && !mode.equalsIgnoreCase("serial")) {
            throw invalid("The copy loop '" + copy.get("name").asString() + "' has an invalid mode '" + mode
                + "': it is 'parallel' or 'serial'.");
        }
        if (copy.has("batchSize") && (!copy.get("batchSize").isIntegralNumber() || copy.get("batchSize").asInt() < 1)) {
            throw invalid("The copy loop '" + copy.get("name").asString() + "' needs a 'batchSize' of at least 1.");
        }
    }

    private static ObjectNode objectOrEmpty(JsonNode value, String property) {
        if (value.isMissingNode() || value.isNull()) {
            return JsonNodeFactory.instance.objectNode();
        }
        if (!(value instanceof ObjectNode object)) {
            throw invalid("The template '" + property + "' must be an object.");
        }
        return object;
    }

    /** An {@code InvalidTemplate} with Azure's validation prefix and {@code message} quoted, as Azure words it. */
    static TemplateException invalid(String message) {
        return new TemplateException(INVALID_TEMPLATE, VALIDATION_FAILED + "'" + message + "'");
    }
}
