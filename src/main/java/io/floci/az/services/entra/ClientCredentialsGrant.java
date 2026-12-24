package io.floci.az.services.entra;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.core.Response;

import java.util.LinkedHashMap;
import java.util.List;

/**
 * {@code grant_type=client_credentials}: an app-only token for the client's service principal. The app roles
 * assigned to it on a registered resource application become the token's {@code roles} claim.
 */
@ApplicationScoped
public class ClientCredentialsGrant implements GrantHandler {

    private final TokenIssuer tokenIssuer;
    private final EntraResponses responses;
    private final DirectoryReader directory;
    private final AppRoleAssignments appRoles;

    @Inject
    public ClientCredentialsGrant(TokenIssuer tokenIssuer, EntraResponses responses, DirectoryReader directory,
                                  AppRoleAssignments appRoles) {
        this.tokenIssuer = tokenIssuer;
        this.responses = responses;
        this.directory = directory;
        this.appRoles = appRoles;
    }

    @Override
    public String grantType() {
        return "client_credentials";
    }

    @Override
    public boolean requiresClientCredential() {
        return true;
    }

    @Override
    public Response handle(TokenRequest request) {
        String resource = Scopes.clientCredentialsAudience(request.scope(), request.baseUrl());
        // A v2.0 token names a registered API by its application id, even when the scope used its App ID URI.
        String audience = request.v2() && resource.contains("://")
                ? directory.resourceApplication(request.directoryTenantId(), resource)
                        .map(DirectoryReader.ResourceApplication::appId).orElse(resource)
                : resource;
        List<String> roles = appRoles.roles(request.directoryTenantId(), audience, List.of(request.clientObjectId()));
        String token = tokenIssuer.issue(new TokenIssuer.TokenSpec(
                request.tenantId(), request.issuer(), audience, request.clientObjectId(),
                request.clientObjectId(), request.appId(), null, request.tokenVersion(), "app",
                request.lifetimeSeconds()), TokenIssuer.withRoles(new LinkedHashMap<>(), roles));
        if (!request.v2()) {
            return responses.v1Token(new EntraResponses.V1Token(token, audience, null, null, null, null));
        }
        return responses.token(token, null, request.lifetimeSeconds(), null);
    }
}
