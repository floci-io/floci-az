package io.floci.az.core;

import jakarta.inject.Inject;
import jakarta.ws.rs.DELETE;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.PATCH;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.PUT;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.UriInfo;

/**
 * The deprecated {@code /_admin} control-plane prefix. Only {@code POST /_admin/reset} is left,
 * answering {@code 204} as it always has and logging one deprecation warning per process that names
 * {@code POST /_floci/state/reset}. Any other {@code /_admin} path, including the removed {@code /_admin/accounts}
 * stubs, gets the control plane's JSON 404. The whole prefix goes once the Floci clients have moved to
 * {@code /_floci}.
 */
@Path("/_admin")
@Produces(MediaTypes.APPLICATION_JSON_UTF8)
public class AdminController {

    static final String RESET_PATH = "/_admin/reset";

    private final EmulatorStateReset stateReset;
    private final LegacyPathDeprecation deprecation;

    @Inject
    public AdminController(EmulatorStateReset stateReset, LegacyPathDeprecation deprecation) {
        this.stateReset = stateReset;
        this.deprecation = deprecation;
    }

    /**
     * Wipes all emulator state across every service (see {@link EmulatorStateReset}). Deprecated:
     * {@code POST /_floci/state/reset} does the same and answers 200; this path keeps its 204 until it is removed.
     */
    @POST
    @Path("/reset")
    public Response reset() {
        deprecation.warnOnce(RESET_PATH, "POST /_floci/state/reset");
        stateReset.resetAll();
        return Response.noContent().build();
    }

    @GET
    @Path("/{any: .*}")
    public Response notFoundGet(@Context UriInfo uri) {
        return notFound(uri);
    }

    @POST
    @Path("/{any: .*}")
    public Response notFoundPost(@Context UriInfo uri) {
        return notFound(uri);
    }

    @PUT
    @Path("/{any: .*}")
    public Response notFoundPut(@Context UriInfo uri) {
        return notFound(uri);
    }

    @DELETE
    @Path("/{any: .*}")
    public Response notFoundDelete(@Context UriInfo uri) {
        return notFound(uri);
    }

    @PATCH
    @Path("/{any: .*}")
    public Response notFoundPatch(@Context UriInfo uri) {
        return notFound(uri);
    }

    private static Response notFound(UriInfo uri) {
        return Response.status(Response.Status.NOT_FOUND)
            .entity(ControlPlaneController.notFoundBody(uri.getRequestUri().getRawPath()))
            .type(MediaType.APPLICATION_JSON)
            .build();
    }
}
