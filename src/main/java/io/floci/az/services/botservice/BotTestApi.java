package io.floci.az.services.botservice;

import io.floci.az.config.EmulatorConfig;
import io.floci.az.core.arm.ArmResourceId;
import io.floci.az.services.entra.DirectoryObject;
import jakarta.inject.Inject;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.DELETE;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.PUT;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.Locale;
import java.util.Optional;
import java.util.Set;

import static io.floci.az.services.botservice.BotProtocol.error;
import static io.floci.az.services.botservice.BotProtocol.text;

/** Explicitly enabled test controls for Teams behavior with no public Azure API equivalent. */
@Path("/_floci/bot-service/{subscription}/{group}/{bot}")
@Consumes(MediaType.APPLICATION_JSON)
@Produces(MediaType.APPLICATION_JSON)
public class BotTestApi {
    private static final Set<String> ACTIONS = Set.of("install", "uninstall", "block", "unblock");
    private final EmulatorConfig config;
    private final BotResources resources;
    private final BotConversations conversations;
    private final BotCallbacks callbacks;

    @Inject
    BotTestApi(EmulatorConfig config, BotResources resources, BotConversations conversations, BotCallbacks callbacks) {
        this.config = config;
        this.resources = resources;
        this.conversations = conversations;
        this.callbacks = callbacks;
    }

    @PUT
    @Path("manifest")
    public Response manifest(@PathParam("subscription") String subscription, @PathParam("group") String group,
                             @PathParam("bot") String bot, JsonNode body) {
        synchronized (conversations.lock()) {
            return bot(subscription, group, bot)
                    .map(state -> conversations.manifest(state.bot(), state.id(), body))
                    .orElseGet(BotTestApi::unknownBot);
        }
    }

    @POST
    @Path("users/{user}/installation")
    public Response installation(@PathParam("subscription") String subscription, @PathParam("group") String group,
                                 @PathParam("bot") String bot, @PathParam("user") String userId, JsonNode body) {
        BotConversations.Transition transition;
        synchronized (conversations.lock()) {
            BotRef state = bot(subscription, group, bot).orElse(null);
            if (state == null) {
                return unknownBot();
            }
            DirectoryObject user = conversations.user(state.bot(), userId).orElse(null);
            if (user == null) {
                return error(404, "UserNotFound", "The Entra user does not exist");
            }
            String action = text(body, "action");
            if (!ACTIONS.contains(action) || body.has("notify") && !body.path("notify").isBoolean()) {
                return error(400, "BadArgument", "Expected install, uninstall, block or unblock and optional notify");
            }
            BotCallbacks.Authentication authentication;
            try {
                authentication = BotCallbacks.Authentication.valueOf(body.path("authentication").asString("valid")
                        .toUpperCase(Locale.ROOT));
            } catch (IllegalArgumentException malformed) {
                return error(400, "BadArgument", "Unknown callback authentication mode");
            }
            transition = conversations.transition(state.bot(), state.id(), user, action,
                    body.path("notify").asBoolean(true), authentication);
        }
        // The receiver may call the Connector while handling its activity. Never hold the state lock during I/O.
        for (BotConversations.Callback callback : transition.callbacks()) {
            synchronized (conversations.lock()) {
                if (!conversations.startCallback(callback)) {
                    continue;
                }
            }
            BotCallbacks.Outcome outcome = callbacks.deliver(callback);
            synchronized (conversations.lock()) {
                conversations.callbackOutcome(callback, outcome);
            }
        }
        return transition.response();
    }

    @PUT
    @Path("users/{user}/failures")
    public Response failures(@PathParam("subscription") String subscription, @PathParam("group") String group,
                             @PathParam("bot") String bot, @PathParam("user") String userId, JsonNode body) {
        synchronized (conversations.lock()) {
            return bot(subscription, group, bot).map(state -> conversations.user(state.bot(), userId)
                    .map(user -> conversations.failures(state.id(), user, body))
                    .orElseGet(() -> error(404, "UserNotFound", "The Entra user does not exist")))
                    .orElseGet(BotTestApi::unknownBot);
        }
    }

    @GET
    @Path("observations")
    public Response observations(@PathParam("subscription") String subscription, @PathParam("group") String group,
                                 @PathParam("bot") String bot) {
        synchronized (conversations.lock()) {
            return bot(subscription, group, bot).map(state -> conversations.inspect(state.id()))
                    .orElseGet(BotTestApi::unknownBot);
        }
    }

    @DELETE
    @Path("state")
    public Response reset(@PathParam("subscription") String subscription, @PathParam("group") String group,
                          @PathParam("bot") String bot) {
        synchronized (conversations.lock()) {
            return bot(subscription, group, bot).map(state -> {
                conversations.remove(state.id());
                return Response.noContent().build();
            }).orElseGet(BotTestApi::unknownBot);
        }
    }

    private Optional<BotRef> bot(String subscription, String group, String bot) {
        if (!config.services().botService().enabled() || !config.services().botService().testApiEnabled()
                || subscription.contains("/") || group.contains("/") || bot.contains("/")) {
            return Optional.empty();
        }
        return ArmResourceId.parse("/subscriptions/" + subscription + "/resourceGroups/" + group
                + "/providers/" + BotResources.BOT + "/" + bot)
                .flatMap(id -> resources.find(id).map(resource -> new BotRef(id, resource)));
    }

    private static Response unknownBot() {
        return error(404, "NotFound", "Unknown Bot Service test resource");
    }

    private record BotRef(ArmResourceId id, ObjectNode bot) {}
}
