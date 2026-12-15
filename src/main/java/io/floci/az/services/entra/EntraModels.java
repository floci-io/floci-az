package io.floci.az.services.entra;

import io.quarkus.runtime.annotations.RegisterForReflection;

import java.time.Instant;
import java.util.List;
import java.util.Set;

/**
 * Domain objects for Microsoft Entra ID emulation. Kept as immutable records and serialised
 * to the {@code entra} storage backend as JSON.
 *
 * <p>{@link AppRegistration}, {@link ClientSecret}, {@link ServicePrincipal}, {@link User},
 * {@link Group} and {@link GroupMembership} are the flat pre-tenant directory format. Nothing
 * writes them any more; {@link GraphDirectoryStore} still reads entries in this format in place.
 */
@RegisterForReflection
public final class EntraModels {

    private EntraModels() {}

    public record Tenant(String id, String displayName) {}

    /** A legacy client secret, in plaintext. {@link GraphDirectoryStore} hashes it when the app is next written. */
    public record ClientSecret(String keyId, String value, String hint) {}

    public record AppRegistration(
        String appId,            // client_id
        String objectId,         // directory object id
        String displayName,
        String tenantId,
        List<ClientSecret> secrets
    ) {}

    public record ServicePrincipal(
        String objectId,
        String appId,
        String displayName,
        String tenantId
    ) {}

    /** A directory user — the subject of ROPC/authorization_code tokens and Graph user lookups. */
    public record User(
        String objectId,
        String upn,
        String displayName,
        String email,
        String tenantId
    ) {}

    /**
     * A directory group. {@code securityEnabled} is kept so Graph's
     * {@code getMemberGroups} can honour {@code securityEnabledOnly}.
     */
    public record Group(
        String objectId,
        String displayName,
        String tenantId,
        boolean securityEnabled
    ) {}

    /** Direct membership of {@code groupId}. No nested-group transitivity yet. */
    public record GroupMembership(String groupId, Set<String> memberObjectIds) {}

    /**
     * A single-use authorization code minted by {@code /authorize} and redeemed by the
     * {@code authorization_code} token grant. {@code tenantId} is the resolved (never
     * {@code common}/{@code organizations}/{@code consumers}) tenant the code was issued under, so
     * redemption can reject cross-tenant use. {@code codeChallenge}/{@code codeChallengeMethod}
     * carry the PKCE challenge to verify against the token request's {@code code_verifier}.
     * {@code resource} is the v1 {@code /oauth2/authorize} request's {@code resource}, null for a
     * v2 code: the access token redeemed from it is issued for that resource. {@code v1Authorize} marks a code
     * from the v1 endpoint, which live Entra redeemed with no {@code resource} as a sign-in token, ignoring a bare
     * {@code User.Read} scope.
     */
    public record AuthorizationCode(
        String code,
        String tenantId,
        String clientId,
        String redirectUri,
        String codeChallenge,
        String codeChallengeMethod,
        String scope,
        String resource,
        boolean v1Authorize,
        String userObjectId,
        String nonce,
        String state,
        Instant expiresAt
    ) {}

    /**
     * Refresh consent; only a SHA-256 digest of its opaque bearer token is stored as the key. {@code resource} and
     * {@code resourceScp} are the {@code aud} and {@code scp} of the access token the grant first minted when it was
     * for a resource rather than for scopes (a v1 code, or a code redeemed at v1); both are null otherwise, as they
     * are in a grant persisted before they existed. {@code lastResource} is the resource the last v1 refresh asked
     * for: live Entra kept minting tokens for it when the next refresh named none.
     */
    public record RefreshToken(String tenantId, String directoryTenantId, String clientId, String userObjectId,
                               String scope, boolean confidentialClient, boolean spa, Instant expiresAt,
                               String resource, String resourceScp, String lastResource) {

        public RefreshToken(String tenantId, String directoryTenantId, String clientId, String userObjectId,
                            String scope, boolean confidentialClient, boolean spa, Instant expiresAt) {
            this(tenantId, directoryTenantId, clientId, userObjectId, scope, confidentialClient, spa, expiresAt,
                    null, null, null);
        }
    }
}
