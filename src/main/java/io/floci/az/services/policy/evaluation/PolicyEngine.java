package io.floci.az.services.policy.evaluation;

import io.floci.az.core.arm.ArmCall;
import io.floci.az.core.arm.ArmResourceId;
import io.floci.az.core.directory.ResourceGroup;
import io.floci.az.core.directory.ResourceGroups;
import io.floci.az.services.policy.PolicyStore;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Evaluates every policy assignment that applies to a write against the request content, the way Azure
 * does before a request reaches its resource provider: assignments are collected by scope, excluded scopes
 * and exemptions drop out, each assigned definition (or each member of an assigned set definition) has its
 * parameters and effect resolved, and the effects run in Azure's order: {@code append} first, since it can
 * change what {@code deny} and {@code audit} then see.
 *
 * <p>Deviations from Azure, all documented on the policy service page: a management-group assignment applies
 * to every subscription because the emulator has no management-group hierarchy; a definition referenced by
 * a built-in id is skipped because built-ins are not seeded; {@code Indexed} mode is approximated as
 * "top-level provider resources"; a PATCH is evaluated on the stored resource with the patch applied
 * ({@code properties} merged, {@code tags} replaced), or on its own body when the resource cannot be read;
 * a PATCH that changes only {@code tags} is evaluated against the definitions whose condition inspects tags;
 * {@code modify}, {@code auditIfNotExists}, {@code deployIfNotExists}, {@code manual} and the resource-provider
 * modes evaluate to nothing; {@code denyAction} refuses a DELETE of the resource or resource group its rule
 * matches, but not the delete of the resource group that holds a matching resource.
 */
@ApplicationScoped
public class PolicyEngine {

    private static final Logger LOG = Logger.getLogger(PolicyEngine.class);

    private static final String MANAGEMENT_GROUPS = "providers/microsoft.management/managementgroups/";
    private static final String RESOURCE_GROUP_TYPE = "Microsoft.Resources/subscriptions/resourceGroups";
    private static final Set<String> IDENTITY_SELECTORS = Set.of("userprincipalid", "groupprincipalid");
    /** The types Azure exempts from denyAction, to prevent lockout scenarios. */
    private static final Set<String> DENY_ACTION_EXEMPT_TYPES = Set.of("microsoft.authorization/denyassignments",
        "microsoft.authorization/locks", "microsoft.blueprint/blueprintassignments", "microsoft.resources/deploymentstacks");

    /**
     * Request-time facts the rule hands the engine.
     *
     * @param tagsOnly a PATCH whose body changes only {@code tags}: Azure then evaluates only the definitions
     *                 whose condition inspects a tags field
     */
    /**
     * @param readOnly an evaluation cycle rather than a write: nothing is applied to the content, and an
     *                 {@code append} whose condition holds records the resource as non-compliant, as Azure's
     *                 compliance evaluation does
     */
    public record Request(ArmCall call, Map<String, Object> content, String apiVersion, Map<String, Object> identity,
                          boolean tagsOnly, boolean readOnly) {

        /** A write-time evaluation, which applies what {@code append} asks for. */
        public Request(ArmCall call, Map<String, Object> content, String apiVersion, Map<String, Object> identity,
                       boolean tagsOnly) {
            this(call, content, apiVersion, identity, tagsOnly, false);
        }
    }

    /**
     * One definition whose {@code if} condition matched, with the effect it resolved to.
     *
     * @param enforced false under {@code enforcementMode: DoNotEnforce}, when the effect is evaluated but not applied
     * @param error    the evaluation failure that made the match a denial, or null
     */
    public record Match(Map<String, Object> assignment, Map<String, Object> definition, Map<String, Object> setDefinition,
                        String referenceId, String effect, boolean enforced, List<Map<String, Object>> trace,
                        String nonComplianceMessage, String error) {
    }

    /**
     * One applicable definition and whether its {@code if} condition matched the resource, matched or not:
     * the compliance verdict of the resource against that assignment.
     *
     * @param exempt true when an exemption lifted the assignment for this resource
     */
    public record Evaluation(Map<String, Object> assignment, Map<String, Object> definition,
                             Map<String, Object> setDefinition, String referenceId, String effect,
                             Map<String, Object> parameters, boolean matched, boolean exempt) {
    }

    /**
     * What the request should do next: the denying matches, if any, every match that fired, and the
     * verdict of every applicable definition, for compliance reporting.
     */
    public record Outcome(List<Match> matches, List<Match> denials, boolean contentChanged, List<Evaluation> evaluations) {
        public boolean denied() {
            return !denials.isEmpty();
        }
    }

    private final PolicyStore store;
    private final ResourceGroups resourceGroups;

    @Inject
    public PolicyEngine(PolicyStore store, ResourceGroups resourceGroups) {
        this.store = store;
        this.resourceGroups = resourceGroups;
    }

    /** True for a write the engine evaluates: a PUT or PATCH of a provider resource or of a resource group. */
    public static boolean evaluates(ArmCall call) {
        if (call.id() == null || call.body() == null || !("PUT".equals(call.method()) || "PATCH".equals(call.method()))) {
            return false;
        }
        ArmResourceId id = call.id();
        if (isTagsResource(id)) {
            return false;
        }
        if (id.providerNamespace() != null) {
            return !id.isCollection() && id.name() != null && !isPolicyResource(id);
        }
        return isResourceGroupPath(id);
    }

    /**
     * True for a delete the engine evaluates against {@code denyAction}: a DELETE of one provider resource or of
     * a resource group.
     */
    public static boolean evaluatesDelete(ArmCall call) {
        ArmResourceId id = call.id();
        if (id == null || !"DELETE".equals(call.method()) || isTagsResource(id)) {
            return false;
        }
        if (id.providerNamespace() == null) {
            return isResourceGroupPath(id);
        }
        return !id.isCollection() && id.name() != null && !isPolicyResource(id)
            && !DENY_ACTION_EXEMPT_TYPES.contains(resourceType(id).toLowerCase(Locale.ROOT));
    }

    /**
     * The tags API resource ({@code {scope}/providers/Microsoft.Resources/tags/default}) is not a resource of its own
     * to judge: its body carries the tags under {@code properties.tags}, so a policy reading {@code tags} would see
     * none. At a resource scope the tags reach the resource through an internal {@code PATCH}, which is evaluated
     * against the resource itself.
     */
    static boolean isTagsResource(ArmResourceId id) {
        String path = id.id().toLowerCase(Locale.ROOT);
        int query = path.indexOf('?');
        return (query < 0 ? path : path.substring(0, query)).endsWith("/providers/microsoft.resources/tags/default");
    }

    /** The policy resources themselves are not evaluated, so a deny can never lock policy management out. */
    static boolean isPolicyResource(ArmResourceId id) {
        return "microsoft.authorization".equalsIgnoreCase(id.providerNamespace()) && !id.types().isEmpty()
            && id.types().getFirst().toLowerCase(Locale.ROOT).startsWith("policy");
    }

    static boolean isResourceGroupPath(ArmResourceId id) {
        return id.subscriptionId() != null && id.resourceGroup() != null && id.providerNamespace() == null
            && id.types().size() <= 1;
    }

    static String resourceType(ArmResourceId id) {
        return id.providerNamespace() != null ? id.typePath() : RESOURCE_GROUP_TYPE;
    }

    static String resourceName(ArmResourceId id) {
        return id.providerNamespace() != null ? id.name() : id.resourceGroup();
    }

    /** The assignments as stored right now, one snapshot a caller can hand to several steps of one request. */
    public List<Map<String, Object>> assignments() {
        return List.copyOf(store.listAssignments());
    }

    /**
     * Whether any of {@code assignments} has a scope reaching the resource, before its content is known: what
     * decides whether a PATCH needs the stored resource to be evaluated at all. Selectors, which need the
     * content, are not applied.
     */
    public boolean anyAssignmentCovers(ArmResourceId id, List<Map<String, Object>> assignments) {
        String resourceKey = key(id.id());
        for (Map<String, Object> assignment : assignments) {
            Map<String, Object> assignmentProperties = properties(assignment);
            if (!scopeCovers(key(String.valueOf(assignmentProperties.getOrDefault("scope", ""))), resourceKey)) {
                continue;
            }
            boolean excluded = false;
            if (assignmentProperties.get("notScopes") instanceof List<?> notScopes) {
                for (Object notScope : notScopes) {
                    if (notScope instanceof String s && scopeCovers(key(s), resourceKey)) {
                        excluded = true;
                        break;
                    }
                }
            }
            if (!excluded) {
                return true;
            }
        }
        return false;
    }

    public Outcome evaluate(Request request) {
        return evaluate(request, assignments());
    }

    /** Evaluates against {@code assignments}, the snapshot the caller already used to decide what to read. */
    public Outcome evaluate(Request request, List<Map<String, Object>> assignments) {
        ArmCall call = request.call();
        ArmResourceId id = call.id();
        String resourceKey = key(id.id());
        Map<String, Object> content = request.content();
        String resourceType = resourceType(id);
        String resourceName = resourceName(id);
        fillComputedFields(content, id, resourceType, resourceName);

        EvaluationContext base = new EvaluationContext(content, id, resourceType, resourceName,
            requestContext(request), resourceGroupFacts(id), subscriptionFacts(id));

        List<Candidate> candidates = new ArrayList<>();
        for (Map<String, Object> assignment : assignments) {
            if (!applies(assignment, resourceKey, content, resourceType)) {
                continue;
            }
            expand(assignment, candidates, base);
        }

        List<Match> matches = new ArrayList<>();
        List<Match> denials = new ArrayList<>();
        List<Evaluation> evaluations = new ArrayList<>();
        boolean changed = false;
        boolean deleting = "DELETE".equals(call.method());
        for (String phase : List.of("append", "deny", "audit", "other")) {
            for (Candidate candidate : candidates) {
                String effect = candidate.effect();
                boolean inPhase = switch (phase) {
                    case "append" -> effect.equals("append");
                    case "deny" -> effect.equals("deny");
                    case "audit" -> effect.equals("audit");
                    default -> !Set.of("append", "deny", "audit", "disabled").contains(effect);
                };
                if (!inPhase || (deleting && !deniesDelete(candidate)) || !isApplicable(candidate, base)
                        || (request.tagsOnly() && !inspectsTags(candidate, base))) {
                    continue;
                }
                if (isExempt(candidate, resourceKey, content, resourceType, request.readOnly() ? null : request.identity())) {
                    evaluations.add(evaluation(candidate, false, true));
                    continue;
                }
                Match match = evaluateCandidate(candidate, base);
                int verdict = evaluations.size();
                evaluations.add(evaluation(candidate, match != null, false));
                if (match == null) {
                    continue;
                }
                if (match.error() != null) {
                    // A rule the engine cannot evaluate denies the request rather than silently standing aside.
                    if (match.enforced()) {
                        match = new Match(match.assignment(), match.definition(), match.setDefinition(), match.referenceId(),
                            "deny", true, match.trace(), match.nonComplianceMessage(), match.error());
                        denials.add(match);
                    }
                } else if ("append".equals(effect) && match.enforced() && request.readOnly()) {
                    // An evaluation cycle applies nothing: the resource lacks what the append would add.
                } else if ("append".equals(effect) && match.enforced()) {
                    String conflict;
                    try {
                        conflict = append(candidate, base.forDefinition(candidate.parameters(), candidate.policy()));
                    } catch (RuntimeException e) {
                        conflict = "The append details could not be applied: " + e.getMessage();
                    }
                    if (conflict != null) {
                        match = new Match(match.assignment(), match.definition(), match.setDefinition(), match.referenceId(),
                            "deny", true, match.trace(), match.nonComplianceMessage(), conflict);
                        denials.add(match);
                    } else {
                        // The resource now carries what the append asked for: its recorded verdict is compliant.
                        changed = true;
                        evaluations.set(verdict, evaluation(candidate, false, false));
                    }
                } else if (("deny".equals(effect) || deleting) && match.enforced()) {
                    denials.add(match);
                }
                matches.add(match);
            }
        }
        return new Outcome(List.copyOf(matches), List.copyOf(denials), changed, List.copyOf(evaluations));
    }

    private static Evaluation evaluation(Candidate candidate, boolean matched, boolean exempt) {
        return new Evaluation(candidate.assignment(), candidate.definition(), candidate.setDefinition(), candidate.referenceId(),
            candidate.effect(), candidate.parameters(), matched, exempt);
    }

    /**
     * A {@code denyAction} whose details name the delete action, the only action Azure supports. A candidate whose
     * parameters could not be resolved has lost its effect, so an override decides, or else its details alone.
     */
    private static boolean deniesDelete(Candidate candidate) {
        Object rule = properties(candidate.definition()).get("policyRule");
        Object then = rule instanceof Map<?, ?> r ? ResourceFields.get(r, "then") : null;
        Object details = then instanceof Map<?, ?> t ? ResourceFields.get(t, "details") : null;
        Object actionNames = details instanceof Map<?, ?> d ? ResourceFields.get(d, "actionNames") : null;
        String effect = candidate.effect();
        if (candidate.error() != null) {
            String overridden = overriddenEffect(candidate.assignment(), candidate.referenceId());
            effect = overridden == null ? "denyaction" : overridden;
        }
        return "denyaction".equals(effect) && actionNames instanceof List<?> names
            && names.stream().anyMatch(name -> "delete".equalsIgnoreCase(String.valueOf(name)));
    }

    /** Whether the definition's mode covers the resource and the definition carries a rule to evaluate. */
    private static boolean isApplicable(Candidate candidate, EvaluationContext base) {
        Map<String, Object> definitionProperties = properties(candidate.definition());
        String mode = String.valueOf(definitionProperties.getOrDefault("mode", "Indexed"));
        if ("indexed".equalsIgnoreCase(mode) && !supportsTagsAndLocation(base.id)) {
            return false;
        }
        Object rule = definitionProperties.get("policyRule");
        return rule instanceof Map<?, ?> r && ResourceFields.get(r, "if") instanceof Map<?, ?>;
    }

    // ── Applicability ───────────────────────────────────────────────────────────

    private static boolean applies(Map<String, Object> assignment, String resourceKey, Map<String, Object> content,
                                   String resourceType) {
        String scope = key(String.valueOf(properties(assignment).getOrDefault("scope", "")));
        if (!scopeCovers(scope, resourceKey)) {
            return false;
        }
        if (properties(assignment).get("notScopes") instanceof List<?> notScopes) {
            for (Object notScope : notScopes) {
                if (notScope instanceof String s && scopeCovers(key(s), resourceKey)) {
                    return false;
                }
            }
        }
        // The identity selectors belong to exemptions: on an assignment they select nothing.
        return selectorsAdmit(properties(assignment).get("resourceSelectors"), content, resourceType, null);
    }

    /** A scope covers a resource at or below it; a management group covers every subscription (no hierarchy). */
    static boolean scopeCovers(String scopeKey, String resourceKey) {
        if (scopeKey.isEmpty()) {
            return false;
        }
        if (scopeKey.startsWith(MANAGEMENT_GROUPS)) {
            return resourceKey.startsWith("subscriptions/");
        }
        return resourceKey.equals(scopeKey) || resourceKey.startsWith(scopeKey + "/");
    }

    /**
     * Resource selectors admit a resource when any selector set matches it in full; none means all resources.
     *
     * @param identity the caller's claims, or null when there is no caller to exempt: an identity selector then
     *                 matches nothing, whichever of {@code in} and {@code notIn} it uses
     */
    static boolean selectorsAdmit(Object resourceSelectors, Map<String, Object> content, String resourceType,
                                  Map<String, Object> identity) {
        if (!(resourceSelectors instanceof List<?> sets) || sets.isEmpty()) {
            return true;
        }
        for (Object set : sets) {
            if (!(set instanceof Map<?, ?> selectorSet)) {
                continue;
            }
            Object selectors = ResourceFields.get(selectorSet, "selectors");
            if (!(selectors instanceof List<?> list) || list.isEmpty()) {
                return true;
            }
            boolean all = true;
            for (Object selector : list) {
                if (!(selector instanceof Map<?, ?> s) || !selectorMatches(s, content, resourceType, identity)) {
                    all = false;
                    break;
                }
            }
            if (all) {
                return true;
            }
        }
        return false;
    }

    private static boolean selectorMatches(Map<?, ?> selector, Map<String, Object> content, String resourceType,
                                           Map<String, Object> identity) {
        String kind = String.valueOf(ResourceFields.get(selector, "kind")).toLowerCase(Locale.ROOT);
        Object in = ResourceFields.get(selector, "in");
        Object notIn = ResourceFields.get(selector, "notIn");
        if (identity == null && IDENTITY_SELECTORS.contains(kind)) {
            return false;
        }
        Object subject = switch (kind) {
            case "resourcelocation" -> ResourceFields.normalizeLocation(content.get("location"));
            case "resourcetype" -> resourceType;
            case "resourcewithoutlocation" -> content.get("location") == null ? "subscriptionLevelResources" : null;
            case "userprincipalid" -> identity.get("oid");
            case "groupprincipalid" -> identity.get("groups");
            default -> null;
        };
        List<?> subjects = subject instanceof List<?> several ? several : subject == null ? List.of() : List.of(subject);
        if (in instanceof List<?> allowed) {
            return subjects.stream().anyMatch(s -> containsIgnoreCase(allowed, String.valueOf(s)));
        }
        if (notIn instanceof List<?> blocked) {
            return subjects.stream().noneMatch(s -> containsIgnoreCase(blocked, String.valueOf(s)));
        }
        return true;
    }

    private static boolean containsIgnoreCase(List<?> values, String subject) {
        for (Object value : values) {
            String candidate = value instanceof String s ? s : String.valueOf(value);
            if (subject.equalsIgnoreCase(candidate)
                    || subject.equalsIgnoreCase(ResourceFields.normalizeLocation(candidate))) {
                return true;
            }
        }
        return false;
    }

    private boolean isExempt(Candidate candidate, String resourceKey, Map<String, Object> content, String resourceType,
                             Map<String, Object> identity) {
        String assignmentId = String.valueOf(candidate.assignment().get("id")).toLowerCase(Locale.ROOT);
        for (Map<String, Object> exemption : store.listExemptions()) {
            Map<String, Object> properties = properties(exemption);
            if (!assignmentId.equalsIgnoreCase(String.valueOf(properties.get("policyAssignmentId")))) {
                continue;
            }
            String scope = exemptionScope(exemption);
            if (!scopeCovers(scope, resourceKey)) {
                continue;
            }
            if (properties.get("expiresOn") instanceof String expiresOn && isPast(expiresOn)) {
                continue;
            }
            if (properties.get("policyDefinitionReferenceIds") instanceof List<?> ids && !ids.isEmpty()
                    && (candidate.referenceId() == null || !containsIgnoreCase(ids, candidate.referenceId()))) {
                continue;
            }
            if (!selectorsAdmit(properties.get("resourceSelectors"), content, resourceType, identity)) {
                continue;
            }
            return true;
        }
        return false;
    }

    private static String exemptionScope(Map<String, Object> exemption) {
        String id = String.valueOf(exemption.get("id"));
        int marker = id.toLowerCase(Locale.ROOT).lastIndexOf("/providers/microsoft.authorization/policyexemptions/");
        return key(marker > 0 ? id.substring(0, marker) : id);
    }

    private static boolean isPast(String dateTime) {
        try {
            return OffsetDateTime.parse(dateTime).isBefore(OffsetDateTime.now());
        } catch (RuntimeException e) {
            return false;
        }
    }

    // ── Expansion ───────────────────────────────────────────────────────────────

    /** One assigned definition with its resolved parameters and effect, or the failure that resolving them raised. */
    private record Candidate(Map<String, Object> assignment, Map<String, Object> definition,
                             Map<String, Object> setDefinition, String referenceId, Map<String, Object> parameters,
                             Map<String, Object> policy, String effect, boolean enforced, String nonComplianceMessage,
                             String error) {
    }

    private void expand(Map<String, Object> assignment, List<Candidate> out, EvaluationContext base) {
        Map<String, Object> assignmentProperties = properties(assignment);
        String targetId = String.valueOf(assignmentProperties.get("policyDefinitionId"));
        boolean enforced = !"DoNotEnforce".equalsIgnoreCase(String.valueOf(assignmentProperties.getOrDefault("enforcementMode", "Default")));
        Map<String, Object> assignmentParameters = parameterValues(assignmentProperties.get("parameters"));
        if (targetId.toLowerCase(Locale.ROOT).contains("/policysetdefinitions/")) {
            Map<String, Object> setDefinition = store.getSetDefinition(targetId);
            if (setDefinition == null) {
                LOG.debugf("Policy: set definition %s is not stored (built-in?), assignment %s evaluates nothing",
                    targetId, assignment.get("id"));
                return;
            }
            Map<String, Object> setProperties = properties(setDefinition);
            Map<String, Object> setParameters = resolveParameters(setProperties.get("parameters"), assignmentParameters, null);
            EvaluationContext setContext = base.forDefinition(setParameters, Map.of());
            if (!(setProperties.get("policyDefinitions") instanceof List<?> references)) {
                return;
            }
            for (Object reference : references) {
                if (!(reference instanceof Map<?, ?> ref)) {
                    continue;
                }
                String definitionId = String.valueOf(ResourceFields.get(ref, "policyDefinitionId"));
                Map<String, Object> definition = store.getDefinition(definitionId);
                if (definition == null) {
                    LOG.debugf("Policy: definition %s is not stored (built-in?), skipped", definitionId);
                    continue;
                }
                String referenceId = ResourceFields.get(ref, "policyDefinitionReferenceId") instanceof String r ? r : null;
                Map<String, Object> referenceValues = new LinkedHashMap<>();
                if (ResourceFields.get(ref, "parameters") instanceof Map<?, ?> refParameters) {
                    for (Map.Entry<?, ?> entry : refParameters.entrySet()) {
                        Object value = entry.getValue() instanceof Map<?, ?> v ? ResourceFields.get(v, "value") : entry.getValue();
                        referenceValues.put(String.valueOf(entry.getKey()), value);
                    }
                }
                addCandidate(out, assignment, definition, setDefinition, referenceId, referenceValues, setContext, enforced);
            }
            return;
        }
        Map<String, Object> definition = store.getDefinition(targetId);
        if (definition == null) {
            LOG.debugf("Policy: definition %s is not stored (built-in?), assignment %s evaluates nothing",
                targetId, assignment.get("id"));
            return;
        }
        addCandidate(out, assignment, definition, null, null, assignmentParameters, null, enforced);
    }

    private void addCandidate(List<Candidate> out, Map<String, Object> assignment, Map<String, Object> definition,
                              Map<String, Object> setDefinition, String referenceId, Map<String, Object> givenValues,
                              EvaluationContext valueContext, boolean enforced) {
        Map<String, Object> definitionProperties = properties(definition);
        String mode = String.valueOf(definitionProperties.getOrDefault("mode", "Indexed"));
        if (mode.contains(".")) {
            return; // a resource-provider mode (Microsoft.Kubernetes.Data and the like) is not evaluated here
        }
        Map<String, Object> policy = EvaluationContext.policyFacts(String.valueOf(assignment.get("id")),
            String.valueOf(definition.get("id")), setDefinition == null ? null : String.valueOf(setDefinition.get("id")),
            referenceId);
        Map<String, Object> parameters;
        try {
            parameters = resolveParameters(definitionProperties.get("parameters"), givenValues, valueContext);
        } catch (RuntimeException e) {
            LOG.warnf("Policy: cannot resolve parameters of %s for %s: %s", definition.get("id"), assignment.get("id"), e.getMessage());
            // A member an override disables stays disabled even when its parameters cannot be resolved.
            if ("disabled".equals(resolveEffect(assignment, definitionProperties, givenValues, policy, referenceId, null))) {
                return;
            }
            out.add(new Candidate(assignment, definition, setDefinition, referenceId, givenValues, policy, "deny", enforced,
                nonComplianceMessage(assignment, referenceId), "Parameters could not be resolved: " + e.getMessage()));
            return;
        }
        String effect = resolveEffect(assignment, definitionProperties, parameters, policy, referenceId, valueContext);
        if ("disabled".equals(effect)) {
            return;
        }
        out.add(new Candidate(assignment, definition, setDefinition, referenceId, parameters, policy, effect, enforced,
            nonComplianceMessage(assignment, referenceId), null));
    }

    /** Parameter values given as {@code {name: {value: ...}}} or {@code {name: value}}. */
    static Map<String, Object> parameterValues(Object raw) {
        Map<String, Object> values = new LinkedHashMap<>();
        if (raw instanceof Map<?, ?> map) {
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                Object value = entry.getValue() instanceof Map<?, ?> v && ResourceFields.containsKey(v, "value")
                    ? ResourceFields.get(v, "value") : entry.getValue();
                values.put(String.valueOf(entry.getKey()), value);
            }
        }
        return values;
    }

    /**
     * Resolves a definition's declared parameters: a given value (evaluated in {@code valueContext} when it is
     * an expression, as set-definition references may be) wins over the declared default.
     */
    private static Map<String, Object> resolveParameters(Object declarations, Map<String, Object> given,
                                                         EvaluationContext valueContext) {
        Map<String, Object> resolved = new LinkedHashMap<>();
        if (declarations instanceof Map<?, ?> declared) {
            for (Map.Entry<?, ?> entry : declared.entrySet()) {
                String name = String.valueOf(entry.getKey());
                Object value = null;
                boolean found = false;
                for (Map.Entry<String, Object> candidate : given.entrySet()) {
                    if (candidate.getKey().equalsIgnoreCase(name)) {
                        value = candidate.getValue();
                        found = true;
                        break;
                    }
                }
                if (!found && entry.getValue() instanceof Map<?, ?> declaration) {
                    value = ResourceFields.get(declaration, "defaultValue");
                }
                if (valueContext != null) {
                    value = ArmExpressions.evaluateDeep(value, valueContext);
                }
                resolved.put(name, value);
            }
        }
        for (Map.Entry<String, Object> entry : given.entrySet()) {
            resolved.putIfAbsent(entry.getKey(), valueContext == null ? entry.getValue()
                : ArmExpressions.evaluateDeep(entry.getValue(), valueContext));
        }
        return resolved;
    }

    /** The effect the assignment's overrides pick, else the definition's own, parameters resolved; lowercase. */
    private static String resolveEffect(Map<String, Object> assignment, Map<String, Object> definitionProperties,
                                        Map<String, Object> parameters, Map<String, Object> policy, String referenceId,
                                        EvaluationContext valueContext) {
        String overridden = overriddenEffect(assignment, referenceId);
        if (overridden != null) {
            return overridden;
        }
        Object rule = definitionProperties.get("policyRule");
        Object then = rule instanceof Map<?, ?> r ? ResourceFields.get(r, "then") : null;
        Object effect = then instanceof Map<?, ?> t ? ResourceFields.get(t, "effect") : null;
        if (effect instanceof String text && text.trim().startsWith("[")) {
            EvaluationContext ctx = valueContext != null ? valueContext.forDefinition(parameters, policy)
                : new EvaluationContext(Map.of(), null, null, null, Map.of(), null, Map.of()).forDefinition(parameters, policy);
            try {
                effect = ArmExpressions.evaluate(text, ctx);
            } catch (RuntimeException e) {
                LOG.warnf("Policy: cannot resolve the effect '%s': %s", text, e.getMessage());
                return "deny";
            }
        }
        return effect == null ? "disabled" : String.valueOf(effect).toLowerCase(Locale.ROOT);
    }

    /** The effect an override of the assignment picks for the reference, lowercase; null when none does. */
    private static String overriddenEffect(Map<String, Object> assignment, String referenceId) {
        if (properties(assignment).get("overrides") instanceof List<?> overrides) {
            for (Object override : overrides) {
                if (override instanceof Map<?, ?> o && "policyEffect".equalsIgnoreCase(String.valueOf(ResourceFields.get(o, "kind")))
                        && overrideSelects(ResourceFields.get(o, "selectors"), referenceId)) {
                    return String.valueOf(ResourceFields.get(o, "value")).toLowerCase(Locale.ROOT);
                }
            }
        }
        return null;
    }

    private static boolean overrideSelects(Object selectors, String referenceId) {
        if (!(selectors instanceof List<?> list) || list.isEmpty()) {
            return true;
        }
        for (Object selector : list) {
            if (!(selector instanceof Map<?, ?> s)) {
                continue;
            }
            if (!"policyDefinitionReferenceId".equalsIgnoreCase(String.valueOf(ResourceFields.get(s, "kind")))) {
                continue;
            }
            Object in = ResourceFields.get(s, "in");
            Object notIn = ResourceFields.get(s, "notIn");
            if (in instanceof List<?> allowed && (referenceId == null || !containsIgnoreCase(allowed, referenceId))) {
                return false;
            }
            if (notIn instanceof List<?> blocked && referenceId != null && containsIgnoreCase(blocked, referenceId)) {
                return false;
            }
        }
        return true;
    }

    private static String nonComplianceMessage(Map<String, Object> assignment, String referenceId) {
        if (!(properties(assignment).get("nonComplianceMessages") instanceof List<?> messages)) {
            return null;
        }
        String general = null;
        for (Object entry : messages) {
            if (!(entry instanceof Map<?, ?> m)) {
                continue;
            }
            Object forReference = ResourceFields.get(m, "policyDefinitionReferenceId");
            Object message = ResourceFields.get(m, "message");
            if (forReference instanceof String r && !r.isBlank()) {
                if (referenceId != null && r.equalsIgnoreCase(referenceId)) {
                    return message == null ? null : String.valueOf(message);
                }
            } else if (general == null && message != null) {
                general = String.valueOf(message);
            }
        }
        return general;
    }

    // ── Evaluation ──────────────────────────────────────────────────────────────

    private static Match evaluateCandidate(Candidate candidate, EvaluationContext base) {
        Map<String, Object> definitionProperties = properties(candidate.definition());
        Object rule = definitionProperties.get("policyRule");
        Object condition = rule instanceof Map<?, ?> r ? ResourceFields.get(r, "if") : null;
        if (!(condition instanceof Map<?, ?> ifCondition)) {
            return null;
        }
        if (candidate.error() != null) {
            return new Match(candidate.assignment(), candidate.definition(), candidate.setDefinition(), candidate.referenceId(),
                candidate.effect(), candidate.enforced(), List.of(), candidate.nonComplianceMessage(), candidate.error());
        }
        EvaluationContext ctx = base.forDefinition(candidate.parameters(), candidate.policy());
        Map<String, Object> content = base.content;
        List<Map<String, Object>> trace = new ArrayList<>();
        boolean matched;
        String error = null;
        try {
            @SuppressWarnings("unchecked")
            Map<String, Object> typed = (Map<String, Object>) ifCondition;
            matched = PolicyRuleEvaluator.evaluate(typed, ctx, trace);
        } catch (RuntimeException e) {
            // A rule that cannot be evaluated denies the request, whatever its effect would have been.
            LOG.warnf("Policy: evaluation of %s failed for %s: %s", candidate.definition().get("id"), content.get("id"), e.getMessage());
            matched = true;
            error = e.getMessage();
        }
        if (!matched) {
            return null;
        }
        return new Match(candidate.assignment(), candidate.definition(), candidate.setDefinition(), candidate.referenceId(),
            candidate.effect(), candidate.enforced(), trace, candidate.nonComplianceMessage(), error);
    }

    /** True when the candidate's {@code if} condition inspects a tags field, its parameters resolved. */
    private static boolean inspectsTags(Candidate candidate, EvaluationContext base) {
        Object rule = properties(candidate.definition()).get("policyRule");
        Object condition = rule instanceof Map<?, ?> r ? ResourceFields.get(r, "if") : null;
        return PolicyRuleEvaluator.inspectsTags(condition, base.forDefinition(candidate.parameters(), candidate.policy()));
    }

    /** {@code Indexed} mode covers resource types that take tags and a location: top-level provider resources. */
    static boolean supportsTagsAndLocation(ArmResourceId id) {
        if (id == null || id.providerNamespace() == null || id.isExtension() || id.types().size() != 1) {
            return false;
        }
        String namespace = id.providerNamespace().toLowerCase(Locale.ROOT);
        return !namespace.equals("microsoft.authorization") && !namespace.equals("microsoft.resources");
    }

    /** Applies an append effect's details to the content; returns a conflict description, or null when applied. */
    private static String append(Candidate candidate, EvaluationContext ctx) {
        Object rule = properties(candidate.definition()).get("policyRule");
        Object then = rule instanceof Map<?, ?> r ? ResourceFields.get(r, "then") : null;
        Object details = then instanceof Map<?, ?> t ? ResourceFields.get(t, "details") : null;
        if (!(details instanceof List<?> list)) {
            return null;
        }
        for (Object detail : list) {
            if (!(detail instanceof Map<?, ?> d)) {
                continue;
            }
            String field = ArmExpressions.stringify(ArmExpressions.evaluate(ResourceFields.get(d, "field"), ctx));
            Object value = ArmExpressions.evaluateDeep(ResourceFields.get(d, "value"), ctx);
            String conflict = ContentWriter.append(ctx.content, ctx.resourceType, field, value);
            if (conflict != null) {
                return conflict;
            }
        }
        return null;
    }

    // ── Request facts ───────────────────────────────────────────────────────────

    private static Map<String, Object> requestContext(Request request) {
        Map<String, Object> context = new LinkedHashMap<>();
        context.put("apiVersion", request.apiVersion());
        context.put("identity", request.identity());
        return context;
    }

    private Map<String, Object> resourceGroupFacts(ArmResourceId id) {
        if (id.subscriptionId() == null || id.resourceGroup() == null) {
            return null;
        }
        Map<String, Object> facts = new LinkedHashMap<>();
        facts.put("id", "/subscriptions/" + id.subscriptionId() + "/resourceGroups/" + id.resourceGroup());
        facts.put("name", id.resourceGroup());
        ResourceGroup group = resourceGroups.get(id.subscriptionId(), id.resourceGroup()).orElse(null);
        facts.put("location", group == null ? null : group.location());
        facts.put("tags", group == null || group.tags() == null ? Map.of() : group.tags());
        facts.put("managedBy", group == null ? null : group.managedBy());
        facts.put("properties", Map.of("provisioningState", group == null || group.provisioningState() == null
            ? "Succeeded" : group.provisioningState()));
        return facts;
    }

    private static Map<String, Object> subscriptionFacts(ArmResourceId id) {
        Map<String, Object> facts = new LinkedHashMap<>();
        facts.put("id", id.subscriptionId() == null ? null : "/subscriptions/" + id.subscriptionId());
        facts.put("subscriptionId", id.subscriptionId());
        facts.put("displayName", "floci-az local");
        return facts;
    }

    /** Azure fills {@code type}, {@code name} and {@code id} from the URL before evaluating the content. */
    private static void fillComputedFields(Map<String, Object> content, ArmResourceId id, String type, String name) {
        content.put("type", type);
        content.put("name", name);
        content.put("id", id.id());
    }

    public static Map<String, Object> properties(Map<String, Object> resource) {
        Object properties = resource == null ? null : resource.get("properties");
        if (properties instanceof Map<?, ?> map) {
            @SuppressWarnings("unchecked")
            Map<String, Object> typed = (Map<String, Object>) map;
            return typed;
        }
        return Map.of();
    }

    /** Lower-cased scope key without a leading slash, the form the policy store compares scopes in. */
    static String key(String id) {
        String lower = id.toLowerCase(Locale.ROOT);
        int start = 0;
        while (start < lower.length() && lower.charAt(start) == '/') {
            start++;
        }
        int end = lower.length();
        while (end > start && lower.charAt(end - 1) == '/') {
            end--;
        }
        return lower.substring(start, end);
    }
}
