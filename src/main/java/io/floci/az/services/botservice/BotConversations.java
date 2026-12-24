package io.floci.az.services.botservice;

import io.floci.az.config.EmulatorConfig;
import io.floci.az.core.arm.ArmResourceId;
import io.floci.az.services.entra.DirectoryEntitySet;
import io.floci.az.services.entra.DirectoryObject;
import io.floci.az.services.entra.GraphDirectoryStore;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.core.Response;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Pattern;

import static io.floci.az.services.botservice.BotProtocol.JSON;
import static io.floci.az.services.botservice.BotProtocol.error;
import static io.floci.az.services.botservice.BotProtocol.text;

@ApplicationScoped
class BotConversations {
    private static final BotProtocol.Failure BLOCKED = new BotProtocol.Failure(403, "ForbiddenOperationException",
            "The recipient blocked writes or removed the Teams app", "MessageWritesBlocked", null);
    private static final Pattern AUTH_VALUE = Pattern.compile("(?i)\\bBearer\\s+[^\\s]+"
            + "|\\beyJ[A-Za-z0-9_-]+\\.eyJ[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]+");
    private static final Pattern SECRET_FIELD = Pattern.compile("(?i)authorization|.*secret.*|.*token.*|.*password.*");

    private final BotResources resources;
    private final GraphDirectoryStore directory;
    private final String serviceUrl;
    // The handler and the test API use this state lock for atomic resource and conversation changes.
    private final Object lock = new Object();
    private final Map<String, Session> sessions = new HashMap<>();

    @Inject
    BotConversations(EmulatorConfig config, BotResources resources, GraphDirectoryStore directory) {
        this.resources = resources;
        this.directory = directory;
        String base = config.services().botService().serviceUrl().orElse(
                config.tls().enabled() ? config.baseUrlHttps() : config.effectiveBaseUrl());
        URI uri = BotProtocol.webUri(base);
        if (!uri.getRawPath().isEmpty() && !"/".equals(uri.getRawPath())) {
            throw new IllegalArgumentException("Bot Service service-url must be an origin");
        }
        serviceUrl = base.replaceFirst("/?$", "/");
    }

    Object lock() {
        return lock;
    }

    String serviceUrl() {
        return serviceUrl;
    }

    void remove(ArmResourceId id) {
        sessions.remove(id.canonicalKey());
    }

    void clear() {
        sessions.clear();
    }

    record Conversation(String id, String userId, String teamsUserId, String serviceUrl) {}

    record Callback(ArmResourceId botId, Session session, long channelGeneration, ObjectNode event,
                    ObjectNode activity, String endpoint, String audience, BotCallbacks.Authentication authentication) {}

    record Transition(Response response, List<Callback> callbacks) {}

    private static final class Installation {
        private boolean installed;
        private boolean blocked;
        private Conversation conversation;
    }

    static final class Session {
        private final Map<String, Installation> installations = new HashMap<>();
        private final Map<String, Conversation> conversations = new HashMap<>();
        private final Map<String, Deque<BotProtocol.Failure>> failures = new HashMap<>();
        private final List<ObjectNode> events = new ArrayList<>();
        private String appId;
        private long sequence;
        private long channelGeneration;

        private ObjectNode addEvent(String operation, String userId, String conversationId, String activityId,
                                    JsonNode payload) {
            ObjectNode entry = JSON.createObjectNode().put("sequence", ++sequence).put("operation", operation)
                    .put("recipient", userId).put("conversationId", conversationId).put("activityId", activityId);
            entry.set("payload", redact(payload));
            events.add(entry);
            return entry;
        }
    }

    private Session session(ArmResourceId id) {
        return sessions.computeIfAbsent(id.canonicalKey(), ignored -> new Session());
    }

    Optional<DirectoryObject> user(ObjectNode bot, String userId) {
        return directory.get(BotResources.identity(bot).tenantId(), DirectoryEntitySet.USERS, userId);
    }

    private Conversation conversation(Session session, Installation installation, DirectoryObject user) {
        if (installation.conversation == null) {
            String id = "a:" + UUID.randomUUID();
            String teamsUserId = "29:" + UUID.nameUUIDFromBytes(
                    (user.tenantId() + ":" + user.id()).getBytes(StandardCharsets.UTF_8));
            installation.conversation = new Conversation(id, user.id(), teamsUserId, serviceUrl);
            session.conversations.put(id, installation.conversation);
        }
        return installation.conversation;
    }

    Response create(ObjectNode bot, ArmResourceId id, JsonNode request) {
        Session state = session(id);
        JsonNode members = request.path("members");
        JsonNode member = members.path(0);
        String aadId = text(member, "aadObjectId");
        String userId = aadId.isEmpty() ? text(member, "id") : aadId;
        String tenant = BotResources.identity(bot).tenantId();
        String explicitTenant = text(request, "tenantId");
        String channelTenant = text(request.path("channelData").path("tenant"), "id");
        ObjectNode attempt = state.addEvent("create", userId, null, null, request);
        String channelId = text(request, "channelId");
        if (!members.isArray() || members.size() != 1 || userId.isBlank()
                || !channelId.isEmpty() && !"msteams".equals(channelId)
                || !botMatches(bot, request.path("bot"))
                || request.has("isGroup") && !request.path("isGroup").isBoolean()
                || request.path("isGroup").asBoolean(false)
                || request.hasNonNull("activity")) {
            return finish(attempt, error(400, "BadArgument", "Expected a Teams personal conversation request"));
        }
        if (explicitTenant.isBlank() && channelTenant.isBlank()) {
            return finish(attempt, error(400, "BadArgument", "A tenant ID is required"));
        }
        if (!matchesOptional(tenant, explicitTenant) || !matchesOptional(tenant, channelTenant)) {
            return finish(attempt, error(403, "Forbidden", "The conversation tenant does not match the bot"));
        }
        if (!resources.enabledForTeams(id)) {
            return finish(attempt, channelDisabled());
        }
        DirectoryObject user = user(bot, userId).orElse(null);
        if (user == null) {
            return finish(attempt, error(404, "UserNotFound", "The Entra user does not exist"));
        }
        Installation installation = state.installations.get(user.id());
        if (installation == null || !installation.installed || installation.blocked) {
            return finish(attempt, error(403, "ForbiddenOperationException", "A personal Teams installation is required"));
        }
        String memberId = text(member, "id");
        if (!memberId.isEmpty() && !user.id().equalsIgnoreCase(memberId)
                && (installation.conversation == null || !installation.conversation.teamsUserId().equals(memberId))) {
            return finish(attempt, error(400, "BadArgument", "Conflicting member IDs"));
        }
        Conversation conversation = conversation(state, installation, user);
        attempt.put("conversationId", conversation.id());
        return finish(attempt, Response.status(201)
                .entity(Map.of("id", conversation.id(), "serviceUrl", conversation.serviceUrl())).build());
    }

    Response send(ObjectNode bot, ArmResourceId id, String conversationId, JsonNode request) {
        Session state = session(id);
        Conversation conversation = state.conversations.get(conversationId);
        String userId = conversation == null ? null : conversation.userId();
        ObjectNode attempt = state.addEvent("send", userId, conversationId, null, request);
        if (conversation == null) {
            return finish(attempt, error(404, "ConversationNotFound", "The conversation does not exist for this bot"));
        }
        if (!resources.enabledForTeams(id)) {
            return finish(attempt, channelDisabled());
        }
        if (user(bot, userId).isEmpty()) {
            return finish(attempt, error(404, "UserNotFound", "The Entra user does not exist"));
        }
        Installation installation = state.installations.get(userId);
        if (!installation.installed || installation.blocked) {
            return finish(attempt, BLOCKED.response());
        }
        if (!validMessage(bot, conversation, request)) {
            return finish(attempt, error(400, "BadArgument", "Expected a message addressed to this conversation"));
        }
        Deque<BotProtocol.Failure> scripted = state.failures.get(userId);
        if (scripted != null && !scripted.isEmpty()) {
            return finish(attempt, scripted.removeFirst().response());
        }
        String activityId = UUID.randomUUID().toString();
        attempt.put("activityId", activityId);
        return finish(attempt, Response.ok(Map.of("id", activityId)).build());
    }

    private static boolean validMessage(ObjectNode bot, Conversation conversation, JsonNode request) {
        JsonNode recipient = request.path("recipient");
        String recipientId = text(recipient, "id");
        String tenant = BotResources.identity(bot).tenantId();
        return "message".equals(text(request, "type"))
                && (!text(request, "text").isBlank() || request.path("attachments").isArray()
                    && !request.path("attachments").isEmpty())
                && matchesOptional(conversation.id(), text(request.path("conversation"), "id"))
                && matchesOptional(tenant, text(request.path("conversation"), "tenantId"))
                && matchesOptional(tenant, text(request.path("channelData").path("tenant"), "id"))
                && matchesOptional("msteams", text(request, "channelId"))
                && matchesOptional(conversation.serviceUrl(), text(request, "serviceUrl"))
                && matchesOptional(conversation.userId(), text(recipient, "aadObjectId"))
                && (matchesOptional(conversation.teamsUserId(), recipientId)
                    || conversation.userId().equalsIgnoreCase(recipientId))
                && botMatches(bot, request.path("from"));
    }

    private static boolean botMatches(ObjectNode bot, JsonNode address) {
        String expected = BotResources.identity(bot).appId();
        String supplied = text(address, "id");
        return matchesOptional(expected, supplied) || ("28:" + expected).equalsIgnoreCase(supplied);
    }

    private static boolean matchesOptional(String expected, String supplied) {
        return supplied.isEmpty() || expected.equalsIgnoreCase(supplied);
    }

    Response manifest(ObjectNode bot, ArmResourceId id, JsonNode manifest) {
        String appId = text(manifest, "id");
        String botAppId = BotResources.identity(bot).appId();
        JsonNode bots = manifest.path("bots");
        if (!isGuid(appId) || appId.equalsIgnoreCase(botAppId) || !bots.isArray() || bots.size() != 1
                || !botAppId.equalsIgnoreCase(text(bots.path(0), "botId"))
                || !hasPersonalScope(bots.path(0).path("scopes"))) {
            return error(400, "InvalidManifest", "Expected a distinct Teams app ID and this bot with personal scope");
        }
        Session state = session(id);
        if (state.appId != null && !state.appId.equalsIgnoreCase(appId)) {
            return error(409, "ManifestConflict", "Reset the Teams state before changing app ID");
        }
        state.appId = appId;
        return Response.noContent().build();
    }

    private static boolean isGuid(String value) {
        try {
            return UUID.fromString(value).toString().equalsIgnoreCase(value);
        } catch (IllegalArgumentException malformed) {
            return false;
        }
    }

    private static boolean hasPersonalScope(JsonNode scopes) {
        if (scopes.isArray()) {
            for (JsonNode scope : scopes) {
                if (scope.isString() && "personal".equals(scope.asString())) {
                    return true;
                }
            }
        }
        return false;
    }

    Transition transition(ObjectNode bot, ArmResourceId id, DirectoryObject user, String action, boolean notify,
                          BotCallbacks.Authentication authentication) {
        Session session = session(id);
        if (session.appId == null) {
            return new Transition(error(409, "ManifestRequired", "Seed the Teams app manifest first"), List.of());
        }
        Installation installation = session.installations.computeIfAbsent(user.id(), ignored -> new Installation());
        boolean previouslyInstalled = installation.installed;
        switch (action) {
            case "install" -> installation.installed = true;
            case "uninstall" -> installation.installed = false;
            case "block" -> installation.blocked = true;
            case "unblock" -> installation.blocked = false;
            default -> throw new IllegalArgumentException("Unknown Teams installation action");
        }
        if (!notify || previouslyInstalled == installation.installed || !resources.enabledForTeams(id)) {
            return new Transition(Response.noContent().build(), List.of());
        }
        Conversation conversation = conversation(session, installation, user);
        boolean added = installation.installed;
        String endpoint = text(bot.path("properties"), "endpoint");
        String audience = BotResources.identity(bot).appId();
        List<Callback> callbacks = new ArrayList<>();
        ObjectNode update = activity(bot, user, conversation, "installationUpdate");
        update.put("action", added ? "add" : "remove");
        callbacks.add(callback(id, session, conversation, update, endpoint, audience, authentication));
        if (added) {
            ObjectNode members = activity(bot, user, conversation, "conversationUpdate");
            members.putArray("membersAdded").add(members.path("recipient")).add(members.path("from"));
            callbacks.add(callback(id, session, conversation, members, endpoint, audience, authentication));
        }
        return new Transition(Response.noContent().build(), List.copyOf(callbacks));
    }

    private static ObjectNode activity(ObjectNode bot, DirectoryObject user, Conversation conversation, String type) {
        ObjectNode activity = JSON.createObjectNode().put("type", type).put("id", UUID.randomUUID().toString())
                .put("timestamp", Instant.now().toString()).put("channelId", "msteams")
                .put("serviceUrl", conversation.serviceUrl());
        activity.putObject("from").put("id", conversation.teamsUserId()).put("aadObjectId", user.id())
                .put("name", user.text("displayName"));
        activity.putObject("recipient").put("id", "28:" + BotResources.identity(bot).appId())
                .put("name", text(bot.path("properties"), "displayName"));
        activity.putObject("conversation").put("id", conversation.id()).put("conversationType", "personal")
                .put("isGroup", false).put("tenantId", user.tenantId());
        activity.putObject("channelData").putObject("tenant").put("id", user.tenantId());
        return activity;
    }

    private static Callback callback(ArmResourceId id, Session session, Conversation conversation, ObjectNode activity,
                                     String endpoint, String audience, BotCallbacks.Authentication authentication) {
        ObjectNode event = session.addEvent("callback", conversation.userId(), conversation.id(),
                text(activity, "id"), activity);
        return new Callback(id, session, session.channelGeneration, event, activity, endpoint, audience, authentication);
    }

    void invalidateChannelCallbacks(ArmResourceId id) {
        Session session = sessions.get(id.canonicalKey());
        if (session != null) {
            session.channelGeneration++;
        }
    }

    boolean startCallback(Callback callback) {
        Session session = sessions.get(callback.botId().canonicalKey());
        if (session != callback.session()) {
            return false;
        }
        if (session.channelGeneration != callback.channelGeneration() || !resources.enabledForTeams(callback.botId())) {
            callback.event().put("status", 0).put("outcome", "cancelled");
            return false;
        }
        callback.event().put("outcome", "sending");
        return true;
    }

    void callbackOutcome(Callback callback, BotCallbacks.Outcome outcome) {
        // Ignore completion of requests whose session was cleared while delivery was in flight.
        if (sessions.get(callback.botId().canonicalKey()) == callback.session()) {
            callback.event().put("status", outcome.status()).put("outcome", outcome.result());
        }
    }

    Response failures(ArmResourceId id, DirectoryObject user, JsonNode body) {
        JsonNode steps = body.path("steps");
        if (!steps.isArray()) {
            return error(400, "BadArgument", "Expected a steps array");
        }
        Deque<BotProtocol.Failure> failures = new ArrayDeque<>();
        for (JsonNode step : steps) {
            int status = step.path("status").asInt(0);
            JsonNode retry = step.path("retryAfter");
            if (!step.path("status").isIntegralNumber() || status != 429 && status != 502 && status != 504
                    || !retry.isMissingNode() && (status != 429 || !retry.isInt() || retry.asInt() < 0)) {
                return error(400, "BadArgument", "Expected 429, 502 or 504; retryAfter is optional for 429");
            }
            String code = switch (status) {
                case 429 -> "TooManyRequests";
                case 502 -> "BadGateway";
                default -> "GatewayTimeout";
            };
            failures.add(new BotProtocol.Failure(status, code, "Scripted Connector failure", null,
                    retry.isMissingNode() ? null : retry.asInt()));
        }
        session(id).failures.put(user.id(), failures);
        return Response.noContent().build();
    }

    Response inspect(ArmResourceId id) {
        Session state = session(id);
        List<ObjectNode> events = state.events.stream().map(ObjectNode::deepCopy).toList();
        return Response.ok(Map.of("attempts", events.stream().filter(event -> !"callback".equals(text(event, "operation"))).toList(),
                "acceptedActivities", events.stream().filter(event -> "send".equals(text(event, "operation"))
                        && "accepted".equals(text(event, "outcome"))).toList(),
                "callbacks", events.stream().filter(event -> "callback".equals(text(event, "operation"))).toList())).build();
    }

    private static Response channelDisabled() {
        return error(403, "ChannelDisabled", "The Microsoft Teams channel is disabled or absent");
    }

    private static Response finish(ObjectNode entry, Response response) {
        int status = response.getStatus();
        entry.put("status", status).put("outcome", status < 300 ? "accepted" : "rejected");
        if (response.getEntity() instanceof JsonNode failure) {
            JsonNode details = failure.path("error");
            entry.put("code", text(details, "code"));
            if (details.has("subCode")) {
                entry.put("subCode", text(details, "subCode"));
            }
        }
        return response;
    }

    private static JsonNode redact(JsonNode value) {
        if (value.isObject()) {
            ObjectNode copy = JSON.createObjectNode();
            value.properties().forEach(field -> {
                if (!SECRET_FIELD.matcher(field.getKey()).matches()) {
                    copy.set(field.getKey(), redact(field.getValue()));
                }
            });
            return copy;
        }
        if (value.isArray()) {
            ArrayNode copy = JSON.createArrayNode();
            value.forEach(element -> copy.add(redact(element)));
            return copy;
        }
        if (value.isString()) {
            return JSON.getNodeFactory().stringNode(AUTH_VALUE.matcher(value.asString()).replaceAll("[redacted]"));
        }
        return value;
    }
}
