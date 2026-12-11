package io.floci.az.services.monitor.activitylog;

import io.floci.az.config.EmulatorConfig;
import io.floci.az.core.JacksonConfig;
import io.floci.az.core.Resettable;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Event;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Predicate;

/**
 * The subscription Activity Log: every management-plane write, delete and action the ARM request gate
 * saw, as {@code Administrative} entries, plus the {@code Policy} entries other services record. Kept in
 * memory, newest last, bounded by {@code floci-az.services.monitor.activity-log.capacity}.
 */
@ApplicationScoped
public class ActivityLog implements Resettable {

    private static final Logger LOG = Logger.getLogger(ActivityLog.class);
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    /** An entry with the sequence number that orders it, which page cursors refer to. */
    public record Entry(long sequence, ActivityLogEvent event) {
    }

    private final Deque<Entry> events = new ArrayDeque<>();
    private final int capacity;
    private final Event<ActivityLogEvent> recorded;
    private long nextSequence = 1;

    @Inject
    public ActivityLog(EmulatorConfig config, Event<ActivityLogEvent> recorded) {
        this(config.services().monitor().activityLog().capacity(), recorded);
    }

    ActivityLog(int capacity) {
        this(capacity, null);
    }

    private ActivityLog(int capacity, Event<ActivityLogEvent> recorded) {
        this.capacity = capacity;
        this.recorded = recorded;
    }

    /**
     * Keeps {@code event} and hands it to its observers (the export of the subscription diagnostic settings), once
     * kept and outside the log's lock; an observer that fails is logged, and fails neither the recording nor the
     * request that made it.
     */
    public void record(ActivityLogEvent event) {
        synchronized (this) {
            if (capacity <= 0) {
                return; // a log that keeps nothing
            }
            if (events.size() >= capacity) {
                events.removeFirst();
            }
            events.addLast(new Entry(nextSequence++, event));
        }
        if (recorded != null) {
            try {
                recorded.fire(event);
            } catch (RuntimeException e) {
                // An observer's failure is the export's, not the request's that wrote the entry.
                LOG.warnv(e, "Activity Log: an observer failed on the entry {0}", event.eventDataId());
            }
        }
    }

    /**
     * The entries of a subscription that satisfy {@code filter}, newest first, as the API lists them;
     * {@code before} limits them to entries recorded before that sequence number, so that a page cursor
     * stays stable while new entries arrive.
     */
    public synchronized List<Entry> query(String subscriptionId, Predicate<ActivityLogEvent> filter, long before) {
        List<Entry> out = new ArrayList<>();
        for (Entry entry : events) {
            ActivityLogEvent event = entry.event();
            if (entry.sequence() < before
                    && (subscriptionId == null || subscriptionId.equalsIgnoreCase(event.subscriptionId()))
                    && filter.test(event)) {
                out.add(entry);
            }
        }
        Collections.reverse(out);
        return out;
    }

    public synchronized List<ActivityLogEvent> events() {
        List<ActivityLogEvent> out = new ArrayList<>(events.size());
        for (Entry entry : events) {
            out.add(entry.event());
        }
        return out;
    }

    @Override
    public synchronized void clear() {
        events.clear();
    }

    /**
     * Records a {@code Policy} category entry for a policy effect that fired on a request, the way Azure
     * writes {@code Microsoft.Authorization/policies/{effect}/action}: a deny or denyAction is {@code Failed} at
     * {@code Error}, an audit {@code Succeeded} at {@code Warning}, anything else {@code Succeeded} at
     * {@code Informational}. {@code policies} carries the definitions involved, serialised as JSON the way
     * the Activity Log stores it. The entry gets an operation id of its own and keeps the request's correlation id,
     * so it lists beside the request's {@code Administrative} entries.
     *
     * @param request  the facts of the evaluated request
     * @param effect   the effect that fired, as the operation name spells it ({@code deny}, {@code denyAction},
     *                 {@code audit}, {@code append})
     * @param policies one map per definition, with the {@code policyDefinitionId}, {@code policyAssignmentId}
     *                 and related keys the Policy event schema lists
     */
    public ActivityLogEvent recordPolicyEffect(RequestFacts request, String effect, List<Map<String, Object>> policies,
                                               String resourceLocation) {
        boolean denied = "deny".equals(effect) || "denyAction".equals(effect);
        String level = switch (effect) {
            case "deny", "denyAction" -> "Error";
            case "audit" -> "Warning";
            default -> "Informational";
        };
        Map<String, String> properties = new LinkedHashMap<>();
        properties.put("isComplianceCheck", "False");
        if (resourceLocation != null) {
            properties.put("resourceLocation", resourceLocation);
        }
        properties.put("ancestors", "");
        properties.put("policies", json(policies));
        Instant now = Instant.now();
        ActivityLogEvent event = new ActivityLogEvent(UUID.randomUUID().toString(), UUID.randomUUID().toString(),
            request.correlationId(), now, now, "Policy", "EndRequest",
            "Microsoft.Authorization/policies/" + effect + "/action", level, denied ? "Failed" : "Succeeded",
            "", request.caller(), request.claims(), request.action(), request.resourceId(), request.httpMethod(),
            request.httpUri(), request.clientRequestId(), request.clientIpAddress(), request.resourceId(),
            request.resourceType(), request.resourceProviderName(), request.resourceGroupName(), request.subscriptionId(),
            request.tenantId(), properties);
        record(event);
        return event;
    }

    /** The request-side facts an entry is built from, shared by the Administrative and Policy recorders. */
    public record RequestFacts(String operationId, String correlationId, String caller, Map<String, String> claims,
                               String action, String httpMethod, String httpUri, String clientRequestId,
                               String clientIpAddress, String resourceId, String resourceType,
                               String resourceProviderName, String resourceGroupName, String subscriptionId,
                               String tenantId) {
    }

    static String json(Object value) {
        try {
            return MAPPER.writeValueAsString(value);
        } catch (JacksonException e) {
            throw new IllegalStateException(e);
        }
    }
}
