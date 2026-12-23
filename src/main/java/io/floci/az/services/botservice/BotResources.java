package io.floci.az.services.botservice;

import io.floci.az.core.AzureRequest;
import io.floci.az.core.arm.ArmResourceId;
import io.floci.az.core.arm.ArmResourceStore;
import io.floci.az.core.arm.ArmResources;
import io.floci.az.core.arm.ArmScope;
import io.floci.az.services.entra.DirectoryEntitySet;
import io.floci.az.services.entra.GraphDirectoryStore;
import io.floci.az.services.entra.TokenValidator.ApplicationIdentity;
import io.floci.core.storage.StorageFactory;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.core.Response;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static io.floci.az.services.botservice.BotProtocol.JSON;
import static io.floci.az.services.botservice.BotProtocol.error;
import static io.floci.az.services.botservice.BotProtocol.text;
import static io.floci.az.services.botservice.BotProtocol.webUri;

@ApplicationScoped
class BotResources {
    static final String PROVIDER = "Microsoft.BotService";
    static final String BOT = PROVIDER + "/botServices";
    static final String CHANNEL = BOT + "/channels";
    static final String TEAMS = "MsTeamsChannel";

    private final ArmResourceStore<ObjectNode> bots;
    private final ArmResourceStore<ObjectNode> channels;
    private final GraphDirectoryStore directory;

    @Inject
    BotResources(StorageFactory storage, GraphDirectoryStore directory) {
        bots = store(storage, BOT);
        channels = store(storage, CHANNEL);
        this.directory = directory;
    }

    private static ArmResourceStore<ObjectNode> store(StorageFactory storage, String type) {
        return ArmResourceStore.create(storage, "bot-service", type, ObjectNode.class,
                node -> text(node, "id"), key -> false);
    }

    Optional<ObjectNode> find(ArmResourceId id) {
        return bots.get(id).map(ArmResourceStore.Stored::value);
    }

    Optional<ObjectNode> find(ApplicationIdentity identity) {
        return bots.all().stream().map(ArmResourceStore.Stored::value)
                .filter(bot -> matches(bot, identity)).findFirst();
    }

    boolean registered(ApplicationIdentity identity) {
        return directory.findByAlternateKey(identity.tenantId(), DirectoryEntitySet.APPLICATIONS,
                "appId", identity.appId()).isPresent();
    }

    static ApplicationIdentity identity(ObjectNode bot) {
        JsonNode props = bot.path("properties");
        return new ApplicationIdentity(text(props, "msaAppTenantId"), text(props, "msaAppId"));
    }

    private static boolean matches(ObjectNode bot, ApplicationIdentity identity) {
        ApplicationIdentity existing = identity(bot);
        return existing.tenantId().equalsIgnoreCase(identity.tenantId())
                && existing.appId().equalsIgnoreCase(identity.appId());
    }

    boolean enabledForTeams(ArmResourceId id) {
        return channels.get(channelId(id)).map(ArmResourceStore.Stored::value)
                .map(channel -> channel.path("properties").path("properties").path("isEnabled").asBoolean(false))
                .orElse(false);
    }

    Response handle(AzureRequest request, ArmResourceId id, BotConversations conversations) {
        boolean channel = CHANNEL.equalsIgnoreCase(id.typePath());
        if ((!channel && !BOT.equalsIgnoreCase(id.typePath())) || id.subscriptionId() == null || id.isExtension()) {
            return error(404, "ResourceNotFound", "Unknown Bot Service resource");
        }
        ArmResourceStore<ObjectNode> store = channel ? channels : bots;
        if (id.isCollection()) {
            if (!"GET".equals(request.method())) {
                return error(405, "MethodNotAllowed", "Expected GET for this collection");
            }
            if (channel && find(id.parent()).isEmpty()) {
                return error(404, "ParentResourceNotFound", "The parent bot does not exist");
            }
            List<ArmResourceStore.Stored<ObjectNode>> entries = channel ? channels.under(id.parent())
                    : bots.list(new ArmScope(id.subscriptionId(), id.resourceGroup()));
            return Response.ok(Map.of("value", entries.stream().map(ArmResourceStore.Stored::value).toList())).build();
        }
        if (id.resourceGroup() == null || (channel && !TEAMS.equalsIgnoreCase(id.name()))) {
            return error(404, "ResourceNotFound", "Unknown Bot Service resource");
        }
        Optional<ObjectNode> existing = store.get(id).map(ArmResourceStore.Stored::value);
        return switch (request.method()) {
            case "GET" -> existing.map(value -> Response.ok(value).build())
                    .orElseGet(() -> error(404, "ResourceNotFound", "The resource does not exist"));
            case "PUT", "PATCH" -> write(request, id, channel, store, existing, conversations);
            case "DELETE" -> {
                boolean deleted = store.delete(id).isPresent();
                if (deleted) {
                    if (channel) {
                        conversations.invalidateChannelCallbacks(id.parent());
                    } else {
                        channels.delete(channelId(id));
                        conversations.remove(id);
                    }
                }
                yield Response.status(deleted ? 200 : 204).build();
            }
            default -> error(405, "MethodNotAllowed", "Unsupported Bot Service operation");
        };
    }

    private Response write(AzureRequest request, ArmResourceId id, boolean channel,
                           ArmResourceStore<ObjectNode> store, Optional<ObjectNode> existing,
                           BotConversations conversations) {
        boolean patch = "PATCH".equals(request.method());
        if (patch && existing.isEmpty()) {
            return error(404, "ResourceNotFound", "The resource does not exist");
        }
        if (channel && find(id.parent()).isEmpty()) {
            return error(404, "ParentResourceNotFound", "The parent bot does not exist");
        }
        ObjectNode body;
        try {
            if (!(JSON.readTree(request.bodyStream()) instanceof ObjectNode input)) {
                return error(400, "InvalidRequestContent", "Expected a JSON object");
            }
            body = patch ? merge(existing.orElseThrow().deepCopy(), input) : input;
        } catch (RuntimeException malformed) {
            return error(400, "InvalidRequestContent", "Expected a valid JSON object");
        }
        if (!(body.path("properties") instanceof ObjectNode props)) {
            return error(400, "InvalidRequestContent", "Expected resource properties");
        }
        Response validation = channel ? validateChannel(props) : validateBot(body, existing, request);
        if (validation != null) {
            return validation;
        }

        body.put("id", existing.map(previous -> text(previous, "id")).orElse(id.id()));
        body.put("name", channel ? TEAMS : id.name());
        body.put("type", channel ? CHANNEL : BOT);
        if (!channel) {
            body.put("location", "global");
        }
        store.put(body);
        if (channel && !props.path("properties").path("isEnabled").asBoolean()) {
            conversations.invalidateChannelCallbacks(id.parent());
        }
        return Response.status(existing.isEmpty() ? 201 : 200).entity(body).build();
    }

    private static Response validateChannel(ObjectNode props) {
        if (!TEAMS.equalsIgnoreCase(text(props, "channelName"))
                || !props.path("properties").path("isEnabled").isBoolean()) {
            return error(400, "InvalidChannel", "Expected MsTeamsChannel with a boolean properties.isEnabled");
        }
        props.put("channelName", TEAMS);
        return null;
    }

    private Response validateBot(ObjectNode bot, Optional<ObjectNode> existing, AzureRequest request) {
        JsonNode props = bot.path("properties");
        if (!props.path("displayName").isString()) {
            return error(400, "InvalidRequestContent", "Expected a string for properties.displayName");
        }
        ApplicationIdentity identity = identity(bot);
        if (!"SingleTenant".equalsIgnoreCase(text(props, "msaAppType")) || !registered(identity)
                || request.scope() != null && !identity.tenantId().equalsIgnoreCase(request.scope().tenantId())) {
            return error(400, "InvalidBotIdentity", "Expected a registered single-tenant application in this tenant");
        }
        if (existing.isPresent() ? !matches(existing.get(), identity) : find(identity).isPresent()) {
            return error(409, "BotIdentityConflict", "A bot identity belongs to one bot and cannot be reassigned");
        }
        try {
            if (!"https".equalsIgnoreCase(webUri(text(props, "endpoint")).getScheme())) {
                throw new IllegalArgumentException("HTTPS is required");
            }
            return null;
        } catch (IllegalArgumentException malformed) {
            return error(400, "InvalidEndpoint", "Expected an HTTPS messaging endpoint");
        }
    }

    private static ObjectNode merge(ObjectNode base, ObjectNode patch) {
        for (Map.Entry<String, JsonNode> property : patch.properties()) {
            JsonNode previous = base.path(property.getKey());
            JsonNode value = property.getValue();
            base.set(property.getKey(), previous instanceof ObjectNode object && value instanceof ObjectNode update
                    ? merge(object, update) : value);
        }
        return base;
    }

    private static ArmResourceId channelId(ArmResourceId bot) {
        return ArmResourceId.parse(bot.id() + "/channels/" + TEAMS).orElseThrow();
    }

    List<Map<String, Object>> indexEntries(ArmScope scope) {
        return bots.list(scope).stream().map(ArmResourceStore.Stored::value)
                .map(node -> ArmResources.indexEntry(JSON.convertValue(node, new TypeReference<Map<String, Object>>() {}))).toList();
    }

    void clear() {
        channels.clear();
        bots.clear();
    }
}
