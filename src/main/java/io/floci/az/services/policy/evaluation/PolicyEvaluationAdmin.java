package io.floci.az.services.policy.evaluation;

import io.floci.az.core.LegacyPathDeprecation;
import io.floci.az.core.MediaTypes;
import jakarta.inject.Inject;
import jakarta.ws.rs.DELETE;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.Response;

import java.util.List;
import java.util.Map;

/**
 * Deprecated inspection of the policy effects that fired: {@code GET /_admin/policy/evaluations} lists them, newest
 * last, optionally narrowed by {@code resourceId}, {@code assignmentId} or {@code effect}; {@code DELETE} empties the
 * log. Every fired effect is also in the subscription's Activity Log, where Azure reports it, so the first call logs
 * one deprecation warning naming that query. Removed with the rest of the {@code /_admin} prefix.
 */
@Path("/_admin/policy")
@Produces(MediaTypes.APPLICATION_JSON_UTF8)
public class PolicyEvaluationAdmin {

    static final String EVALUATIONS_PATH = "/_admin/policy/evaluations";
    static final String REPLACEMENT = "the Activity Log: GET /subscriptions/{subscriptionId}/providers/"
        + "Microsoft.Insights/eventtypes/management/values?$filter=eventTimestamp ge '...' and category eq 'Policy'";

    private final PolicyEvaluationLog log;
    private final LegacyPathDeprecation deprecation;

    @Inject
    public PolicyEvaluationAdmin(PolicyEvaluationLog log, LegacyPathDeprecation deprecation) {
        this.log = log;
        this.deprecation = deprecation;
    }

    @GET
    @Path("/evaluations")
    public List<Map<String, Object>> evaluations(@QueryParam("resourceId") String resourceId,
                                                 @QueryParam("assignmentId") String assignmentId,
                                                 @QueryParam("effect") String effect) {
        deprecation.warnOnce(EVALUATIONS_PATH, REPLACEMENT);
        return log.events(event ->
                (resourceId == null || resourceId.equalsIgnoreCase(event.resourceId()))
                && (assignmentId == null || assignmentId.equalsIgnoreCase(event.policyAssignmentId()))
                && (effect == null || effect.equalsIgnoreCase(event.effect())))
            .stream().map(PolicyEvaluationEvent::toMap).toList();
    }

    @DELETE
    @Path("/evaluations")
    public Response clear() {
        deprecation.warnOnce(EVALUATIONS_PATH, REPLACEMENT);
        log.clear();
        return Response.noContent().build();
    }
}
