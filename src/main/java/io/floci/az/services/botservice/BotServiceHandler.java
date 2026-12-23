package io.floci.az.services.botservice;

import io.floci.az.config.EmulatorConfig;
import io.floci.az.core.AzureRequest;
import io.floci.az.core.AzureServiceHandler;
import io.floci.az.core.ServiceRoutes;
import io.floci.az.core.arm.ArmLane;
import io.floci.az.core.arm.ArmResourceId;
import io.floci.az.core.arm.ArmResourceType;
import io.floci.az.core.arm.ArmScope;
import io.floci.az.core.arm.ArmSurface;
import io.floci.az.core.arm.ArmSurfaceProvider;
import io.floci.az.core.arm.LocationPolicy;
import io.floci.az.core.arm.StoreIndexSource;
import io.floci.az.services.entra.TokenValidator;
import io.floci.az.services.entra.TokenValidator.ApplicationIdentity;
import io.floci.core.lifecycle.Resettable;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.Response;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static io.floci.az.services.botservice.BotProtocol.JSON;
import static io.floci.az.services.botservice.BotProtocol.error;
import static io.floci.az.services.botservice.BotProtocol.text;

@ApplicationScoped
public class BotServiceHandler implements AzureServiceHandler, ArmSurfaceProvider, StoreIndexSource, Resettable {
    public static final String AUDIENCE = "https://api.botframework.com";
    private static final String SERVICE = "bot-service";
    private static final String CONVERSATIONS = "v3/conversations";
    private static final Pattern SEND = Pattern.compile("v3/conversations/([^/]+)/activities");
    private static final List<ArmResourceType> TYPES = List.of(
            ArmResourceType.resourceGroup(BotResources.PROVIDER, "botServices", LocationPolicy.GLOBAL),
            ArmResourceType.child(BotResources.PROVIDER, "botServices/channels"));

    private final EmulatorConfig config;
    private final BotResources resources;
    private final BotConversations conversations;
    private final BotCallbacks callbacks;
    private final TokenValidator tokens;

    @Inject
    BotServiceHandler(EmulatorConfig config, BotResources resources, BotConversations conversations,
                      BotCallbacks callbacks, TokenValidator tokens) {
        this.config = config;
        this.resources = resources;
        this.conversations = conversations;
        this.callbacks = callbacks;
        this.tokens = tokens;
    }

    @Override
    public String getServiceType() {
        return SERVICE;
    }

    @Override
    public boolean enabled(String serviceType) {
        return config.services().botService().enabled();
    }

    @Override
    public ServiceRoutes routes() {
        return ServiceRoutes.builder().provider(BotResources.PROVIDER).build();
    }

    @Override
    public List<ArmSurface> armSurfaces() {
        return List.of(new ArmSurface(BotResources.PROVIDER, ArmLane.FILTER, TYPES, enabled(SERVICE)));
    }

    @Override
    public List<Map<String, Object>> indexEntries(ArmScope scope) {
        return enabled(SERVICE) ? resources.indexEntries(scope) : List.of();
    }

    @Override
    public void clear() {
        synchronized (conversations.lock()) {
            resources.clear();
            conversations.clear();
        }
    }

    @Override
    public Response handle(AzureRequest request) {
        String path = request.resourcePath();
        synchronized (conversations.lock()) {
            if (path.startsWith("v3/")) {
                return connector(request, path);
            }
            return ArmResourceId.parse(path).map(id -> resources.handle(request, id, conversations))
                    .orElseGet(() -> error(404, "ResourceNotFound", "Unknown Bot Service resource"));
        }
    }

    private Response connector(AzureRequest request, String path) {
        if ("GET".equals(request.method())) {
            if ("v3/.well-known/openid-configuration".equals(path)) {
                return Response.ok(callbacks.discovery(conversations.serviceUrl())).build();
            }
            if ("v3/keys".equals(path)) {
                return Response.ok(callbacks.jwks()).build();
            }
        }
        Matcher send = SEND.matcher(path);
        boolean create = CONVERSATIONS.equals(path);
        if (!create && !send.matches()) {
            return error(404, "NotFound", "Unknown Bot Connector route");
        }
        if (!"POST".equals(request.method())) {
            return error(405, "MethodNotAllowed", "Expected POST");
        }
        Optional<ApplicationIdentity> identity = tokens.authenticateApplication(request.headers().getHeaderString(HttpHeaders.AUTHORIZATION), AUDIENCE);
        if (identity.isEmpty() || !resources.registered(identity.get())) {
            return Response.fromResponse(error(401, "Unauthorized", "A valid Bot Connector app token is required"))
                    .header(HttpHeaders.WWW_AUTHENTICATE, "Bearer").build();
        }
        ObjectNode bot = resources.find(identity.get()).orElse(null);
        if (bot == null) {
            return error(403, "Forbidden", "The application is not associated with a Bot Service resource");
        }
        ArmResourceId id = ArmResourceId.parse(text(bot, "id")).orElseThrow();
        ObjectNode body;
        try {
            if (!(JSON.readTree(request.bodyStream()) instanceof ObjectNode input)) {
                return error(400, "BadArgument", "Expected a JSON object");
            }
            body = input;
        } catch (RuntimeException malformed) {
            return error(400, "BadArgument", "Expected a valid JSON object");
        }
        return create ? conversations.create(bot, id, body) : conversations.send(bot, id, send.group(1), body);
    }
}
