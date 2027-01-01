# Microsoft Entra ID

A local **OpenID Connect provider** that issues real **RS256-signed** JWTs with a published
discovery document and JWKS. This replaces the previous static, unsigned-token stub so apps that
*acquire* and *validate* Entra tokens can work fully offline.

> **Phase 1** delivered the OIDC foundation and the two non-interactive grants (**client
> credentials** and **resource-owner password / ROPC**). **Phase 2**
> ([#120](https://github.com/floci-io/floci-az/issues/120)) adds the **authorization code + PKCE**
> grant for interactive (browser SPA) sign-in, plus a narrow Microsoft Graph slice for group
> membership. App registrations and their client secrets are managed through that slice too: see
> [`services/graph.md`](graph.md). Full Graph CRUD is not implemented.

## Features

- **Signed tokens**: RS256 JWTs with a stable signing key persisted across restarts; app-only
  tokens carry `idtyp=app`, user access tokens name the user (`upn` and `unique_name` in v1.0,
  `preferred_username` in v2.0), and every token carries a unique `uti`, matching real Entra
- **Discovery**: `/.well-known/openid-configuration` derived from the request base URL. It
  advertises only what the emulator serves, see [Discovery document](#discovery-document)
- **JWKS**: `/discovery/v2.0/keys` exposing the public signing key (`kty`, `use`, `alg`, `kid`,
  `n`, `e`) plus the self-signed cert chain (`x5c`, `x5t`)
- **Grants**: `client_credentials`, `password` (ROPC), and `authorization_code` (auth code + PKCE),
  v1.0 and v2.0 token shapes and responses; `refresh_token` at both token endpoints; the
  [on-behalf-of](#on-behalf-of) `jwt-bearer` grant at the v2.0 token endpoint
- **Azure-shaped errors**: token errors return `error`, `error_description` (with the `AADSTS`
  code), `error_codes`, `trace_id`, `correlation_id`, `timestamp`, and `error_uri`, plus
  `suberror` (`consent_required`) on a refresh refused for a permission the session never held
- **Dev seed**: a default tenant, a well-known dev app registration, a dev user and a dev group
- **Permissive client authentication by default**: client secrets are not checked, so any
  `client_id` and `client_secret` get a token and `ClientSecretCredential` works with zero setup.
  Set `validate-client-credentials: true` to check them against the directory (see
  [Client credential validation](#client-credential-validation))
- **Optional directory password validation**: `validate-user-credentials: true` verifies
  provisioned user passwords and account status. The default still accepts arbitrary passwords.

## Endpoints

All endpoints are tenant-rooted at the base URL (port `4577`). `{tenant}` may be a tenant id or
`common` / `organizations` / `consumers`.

| Path | Purpose |
|---|---|
| `GET /{tenant}/oauth2/v2.0/authorize` | Authorize endpoint (auth code + PKCE) |
| `GET /{tenant}/oauth2/authorize` | Authorize endpoint (v1.0, takes `resource`) |
| `GET`, `POST /{tenant}/oauth2/v2.0/logout` | [Sign-out](#sign-out) endpoint (v2.0) |
| `GET`, `POST /{tenant}/oauth2/logout` | Sign-out endpoint (v1.0) |
| `POST /{tenant}/oauth2/v2.0/token` | Token endpoint (v2.0) |
| `POST /{tenant}/oauth2/token` | Token endpoint (v1.0) |
| `GET /{tenant}/v2.0/.well-known/openid-configuration` | OpenID discovery |
| `GET /{tenant}/.well-known/openid-configuration` | OpenID discovery |
| `GET /oidc/userinfo`, `POST /oidc/userinfo` | Scoped profile for a locally signed delegated access token |
| `GET /{tenant}/discovery/v2.0/keys` | JWKS |
| `GET /common/userrealm/{username}?api-version=1.0` | Home realm discovery: always `account_type: Managed`, so MSAL username-password sign-in goes straight to the password grant |
| `GET /common/discovery/instance?api-version=1.1&authorization_endpoint=...` | Instance discovery, which MSAL calls before a token request: `tenant_discovery_endpoint` names the OpenID configuration of the authorize URL's tenant on the emulator's own host (`v2.0` for a v2 authorize URL, `common` when none is sent), and the one `metadata` entry names the request host and the other login hosts of its cloud. Azure lists every public cloud there and answers `invalid_instance` for an unknown authority; floci-az answers any authorize URL |

## Discovery document

`GET /{tenant}/v2.0/.well-known/openid-configuration` lists only the grants, endpoints and
response types the emulator implements, so a client that configures itself from discovery fails
early with a clear message instead of calling a route that does not exist:

| Field | Value |
|---|---|
| `issuer` | The configured `issuer`, or `{base}/{tenant}/v2.0` when unset (`common` stays `common`) |
| `authorization_endpoint`, `token_endpoint`, `jwks_uri` | the routes in the table above |
| `grant_types_supported` | `authorization_code`, `client_credentials`, `password`, `refresh_token`; at v2.0 also `urn:ietf:params:oauth:grant-type:jwt-bearer` |
| `response_types_supported` | `code` |
| `response_modes_supported` | `query`, `fragment` |
| `scopes_supported` | `openid`, `profile`, `email`, `offline_access` |
| `end_session_endpoint` | `{base}/{tenant}/oauth2/v2.0/logout` |

The v1.0 document, `GET /{tenant}/.well-known/openid-configuration`, is the same document with the
v1.0 names, as live Entra's v1.0 document has them: `issuer` is `{base}/{tenant}/` (the `iss` of a
v1.0 token, where live Entra says `https://sts.windows.net/{tenant}/`), and the authorize, token
and end-session endpoints are `/oauth2/authorize`, `/oauth2/token` and `/oauth2/logout`. The rest
still follows the v2.0 document: live Entra's v1.0 document lists `scopes_supported` as `openid`
alone, names `/common/discovery/keys` as `jwks_uri`, and adds `/oauth2/devicecode`,
`check_session_iframe` and `/openid/userinfo`, which floci-az does not serve.

There is no `device_authorization_endpoint` and the device code grant is not listed, because it is
not implemented yet. msal-python's `initiate_device_flow` therefore stops with "You need to provide
device authorization endpoint" before sending any request.

When `FLOCI_AZ_SERVICES_ENTRA_ISSUER` is set, discovery and issued tokens use that same issuer,
regardless of the hostname used to fetch discovery. This supports clients reaching Floci-AZ
through different host and Docker addresses. Endpoint URLs still use the request base URL so
the caller can reach them. Without an override, discovery keeps its request-derived issuer.

## Default tenant & dev credentials

| Value | Default |
|---|---|
| Tenant id | `00000000-0000-0000-0000-000000000002` |
| Client id | `11111111-1111-1111-1111-111111111111` |
| Client secret | `floci-az-dev-secret` (checked only when `validate-client-credentials` is on) |
| Dev user (UPN) | `dev-user@floci-az.local` |
| Dev group | `floci-az dev group` (the dev user is a direct member) |

## Interactive sign-in (authorization code + PKCE)

There is no real interactive consent screen: `GET /{tenant}/oauth2/v2.0/authorize` auto-approves
against the seeded dev user (or a different seeded user, selected via `login_hint`) and redirects
straight back to `redirect_uri` with a `code`: no login form, nothing to click through. This keeps
the flow fully scriptable while still exercising the real auth-code+PKCE wire protocol that MSAL
(`@azure/msal-browser`, `@azure/msal-react`, `@azure/msal-node`) speaks.

`login_hint` names a user by `userPrincipalName` or by `mail`, ignoring case. A `userPrincipalName` wins over another
user's `mail`. The `mail` match is for guests, whose `userPrincipalName` is one like
`ana_partner.test#EXT#@example.test` and who
[sign in with their own credentials](https://learn.microsoft.com/en-us/entra/external-id/user-properties). It applies to
every user here, while Entra accepts a member's other address only with
[email as an alternate login ID](https://learn.microsoft.com/en-us/entra/identity/authentication/howto-authentication-use-email-signin).
A hint that matches no user, or the `mail` of more than one, signs in the dev user.

```
GET /{tenant}/oauth2/v2.0/authorize
    ?client_id=11111111-1111-1111-1111-111111111111
    &redirect_uri=https://app.local/callback
    &response_type=code
    &response_mode=query          # or "fragment"
    &scope=openid profile
    &state=...
    &nonce=...
    &code_challenge=...           # PKCE S256 challenge
    &code_challenge_method=S256
    &login_hint=dev-user@floci-az.local   # optional, a userPrincipalName or mail; defaults to the seeded dev user
```

`302`s to `{redirect_uri}?code=...&state=...&session_state=...` (or the same in the fragment for
`response_mode=fragment`).
The issued code is bound to the tenant, `client_id`, and `redirect_uri` from this request: redemption
must repeat the same `client_id`/`redirect_uri` and happen against the same tenant, or it fails with
`invalid_grant`. Redeem the code with `grant_type=authorization_code`:

```bash
curl -s http://localhost:4577/00000000-0000-0000-0000-000000000002/oauth2/v2.0/token \
  -d grant_type=authorization_code \
  -d client_id=11111111-1111-1111-1111-111111111111 \
  -d redirect_uri=https://app.local/callback \
  -d code=<code from the redirect> \
  -d code_verifier=<the PKCE verifier for the challenge you sent>
```

The response carries an `access_token`, plus an `id_token` when `openid` was requested. The ID token's `aud` is always the client
id (per OIDC, regardless of v1.0/v2.0), and it echoes the `nonce` from the `/authorize` request:
MSAL rejects an ID token whose nonce doesn't match. PKCE verification (`S256` or `plain`) is
skipped when `/authorize` was called without a `code_challenge`: `client_id` is still required and
bound to the code, so an omitted challenge no longer hands a usable code to a caller who doesn't
know the client. There is no app-registration redirect-URI allow-list yet,
so any `client_id` is accepted at `/authorize`, matching this phase's permissive client validation
elsewhere (`client_credentials` is likewise accepted without strict validation).

### The v1.0 authorize endpoint

`GET /{tenant}/oauth2/authorize` is the v1.0 form of the same leg. It is the `authorization_uri` a
storage `401` advertises under `parity-overrides.strict-storage-access`. Following Microsoft Learn's
v1.0 authorization code flow page, it names the API with `resource` instead of a permission `scope`.
Its redirect carries a `session_state`, as the v2.0 one does:

```
GET /{tenant}/oauth2/authorize
    ?client_id=11111111-1111-1111-1111-111111111111
    &redirect_uri=https://app.local/callback
    &response_type=code
    &resource=https://storage.azure.com
    &state=...
```

`302`s to `{redirect_uri}?code=...&state=...&session_state=...`. A live Entra tenant was probed
for the rest of this section. The access token redeemed from that code is issued for the `resource`
(its `aud`) with `scp=user_impersonation`, at the v1.0 and the v2.0 token endpoint alike; the
response's `scope` is `user_impersonation` at v1.0 and `{resource}/user_impersonation` at v2.0.
Learn requires `resource` on one of the two v1.0 legs and says the two must match, but Entra
answers a mismatch with a token for the v1.0 token request's `resource`, and so does floci-az. A
code issued without a `resource` takes the token request's. A code with no `resource` on either
leg, such as one from the v2.0 authorize endpoint, is redeemed at v1.0 for the resource of its first
`{resource}/{permission}` scope: `https://storage.azure.com/user_impersonation` gives a token for
`https://storage.azure.com` with `scp=user_impersonation`, as live Entra does. The token's `scp`
lists every permission the code asked of that resource, and none for other resources. A bare
permission such as `User.Read` in a v2.0 code is a Graph one: live Entra redeemed `openid User.Read
offline_access` at v1.0 as a token whose `aud` and `resource` are Graph's app id,
`00000003-0000-0000-c000-000000000000`, with `scope` and `scp` both `User.Read openid
offline_access`. Two cases were not probed. A scope may name its resource by app id, as in
`00000003-0000-0000-c000-000000000000/User.Read`, which Learn's scopes page allows. A v2.0 code that
mixes bare and `https://graph.microsoft.com/` permissions keeps both kinds, since they all name
Graph. A v1.0 authorize code keeps only the qualified ones. A code that names no resource at all is a sign-in, and so is a code from the v1.0
authorize endpoint with only bare scopes, which live Entra ignored there. For it, live Entra returned
an opaque access token with no `resource`, `scope` or `not_before`. floci-az leaves those three out
too, but its access token is a JWT for the client id. The v1.0 token endpoint returns an
`id_token` for every code, with or without `openid` (Learn's v1.0 OpenID Connect page says v1.0
ignores OIDC scopes); the v2.0 endpoint returns one only when `openid` was asked for.

### The v1.0 token response

Every grant answers `POST /{tenant}/oauth2/token` with the v1.0 response, the shape live Entra
returned there: `token_type`, `scope` (when there is one), `expires_in`, `ext_expires_in`,
`expires_on`, `not_before`, `resource`, `access_token`, and `refresh_token` and `id_token` when
issued. `expires_in`, `ext_expires_in`, `expires_on` and `not_before` are JSON strings, the last two
in epoch seconds, equal to the access token's `exp` and `nbf`. `resource` is the access token's
`aud`, and is left out with `not_before` for a sign-in (see above). The v2.0 endpoint keeps its own shape, with `expires_in` as a number and no `resource`,
`expires_on` or `not_before`.

A code redeemed at v1.0 returns a `refresh_token` whether or not `offline_access` was asked for, as
live Entra and Learn's v1.0 code flow page do. Client credentials never return one. The password
grant returns one only at v2.0, as before: Learn has no v1.0 page for it to follow. A v1.0
password request with a `resource` gets a token for it with `scope` and `scp` both
`user_impersonation`, as the code grant does. That one was not probed live: the password grant
cannot satisfy MFA, which the probe account required.

The v1.0 authorize path is matched only as `{tenant}/oauth2/authorize`, so a blob named
`oauth2/authorize` still reaches storage. The v1.0 token path is matched by suffix, so a blob whose
name ends in `oauth2/token` reaches Entra instead.

## Sign-out

`GET` or `POST /{tenant}/oauth2/v2.0/logout`, or the v1.0 `/{tenant}/oauth2/logout`, is where MSAL.js sends the
browser from `logoutRedirect()` and `logoutPopup()`. It follows
[Send a sign-out request](https://learn.microsoft.com/en-us/entra/identity-platform/v2-protocols-oidc#send-a-sign-out-request):

```
GET /{tenant}/oauth2/v2.0/logout
    ?post_logout_redirect_uri=https://app.local/
    &state=...                    # optional; returned in the redirect's query
    &id_token_hint=...            # optional; names the app
```

| Request | Response |
|---|---|
| `post_logout_redirect_uri` is allowed | `302` to it, with `state` when one was sent |
| no `post_logout_redirect_uri`, or one that is not an absolute URI | `200`, a generic signed-out page |
| `id_token_hint` names an app with registered redirect URIs, and none of them matches | `200`, the same page, and a `WARN` in the log |

Entra requires the URI to be one of the app's registered redirect URIs. floci-az checks that when the
`id_token_hint` names an app that has any, under `web`, `spa` or `publicClient`. The comparison is case-sensitive and
ignores the port of a `localhost` URI. Without the hint, or for an app that is unregistered or has no
redirect URIs, any absolute URI is accepted, as at `/authorize`. MSAL.js sends the hint only when the app
passes `idTokenHint`.

There is no sign-in session to end, because `/authorize` approves every request without a cookie: the next one signs
in again without a prompt. Refresh tokens stay valid, as they do in Entra after a
[sign-out](https://learn.microsoft.com/en-us/entra/identity-platform/refresh-tokens#token-revocation). `logout_hint`
is ignored, and front-channel logout requests to other apps are not sent.

## Access token audience and scopes

A v2.0 delegated access token (authorization code, refresh token and password grants) is issued for one
resource: the one the first requested scope other than `openid`, `profile`, `email` and `offline_access`
names.

| Requested scopes | `aud` | `scp` |
|---|---|---|
| OIDC only, such as `openid profile` | Microsoft Graph, `00000003-0000-0000-c000-000000000000` | `openid profile` |
| Graph, such as `openid User.Read` or `openid https://graph.microsoft.com/User.Read` | Microsoft Graph | `openid User.Read` |
| A registered application, such as `openid api://my-api/access_as_user` | its application id | `access_as_user` |
| Any other resource, such as `https://management.azure.com/.default` | the client id | the requested scopes, without `offline_access` |

An application is named by its application id or by one of its `identifierUris`. `.default` stands for every
enabled scope in its `api.oauth2PermissionScopes`, as consent is not modelled. Scopes for a second resource are
left out. An application id on its own names that application, as `{id}/.default` does. The response's `scope`
field lists the scopes the token covers, as they were requested, and the ID token's `aud` is always the client
id.

A v2.0 client credentials token for `{App ID URI}/.default` of a registered application also carries the
application id as `aud`. The v1.0 endpoint is unaffected.

## App roles

Define `appRoles` on an API's application (Graph `POST` or `PATCH /v1.0/applications`, each role with an `id`,
a `value` and `isEnabled`), and assign them on the API's service principal with Graph
`POST /v1.0/servicePrincipals/{id}/appRoleAssignedTo` (see [`services/graph.md`](graph.md)). Access tokens
issued for that API then carry a `roles` claim with the assigned roles' values:

| Token | `roles` |
|---|---|
| Client credentials | the roles assigned to the calling app's service principal |
| Authorization code, refresh token and password grants | the roles assigned to the user, or to a group the user directly belongs to |

A token with no assigned role has no `roles` claim. Disabled roles are left out, and the default-access
assignment (`appRoleId` all zeros) adds nothing. Not modelled: `allowedMemberTypes` is stored but not checked,
nested group membership, `roles` in ID tokens, assignments to a managed identity, and `appRoleAssignmentRequired`, so an unassigned caller still
gets a token.

## On-behalf-of

An API that was called with a user's token exchanges it for a token to another API, keeping the user, with the
[on-behalf-of flow](https://learn.microsoft.com/en-us/entra/identity-platform/v2-oauth2-on-behalf-of-flow):

```bash
curl -s http://localhost:4577/00000000-0000-0000-0000-000000000002/oauth2/v2.0/token \
  -d grant_type=urn:ietf:params:oauth:grant-type:jwt-bearer \
  -d requested_token_use=on_behalf_of \
  -d client_id=<calling API's application id> \
  -d client_secret=<calling API's secret> \
  -d assertion=<the user token the calling API received> \
  --data-urlencode 'scope=api://downstream/access_as_user'
```

The assertion must be a delegated access token this emulator signed in the same tenant, issued to the calling
app (its `aud` is the app's id or one of its App ID URIs), and not expired. The new token keeps the user's `sub`, `oid` and
`preferred_username`, names the calling app as `azp`, and takes `aud`, `scp` and `roles` from `scope` as
described in [Access token audience and scopes](#access-token-audience-and-scopes) and
[App roles](#app-roles). `openid` adds an ID token and `offline_access` a refresh token.

| Request | Response |
|---|---|
| missing `assertion`, `scope` or `requested_token_use` | `400` `invalid_request`, `AADSTS900144` |
| not a JWT, not signed by the emulator, or another issuer | `400` `invalid_grant`, `AADSTS50013` |
| issued to another application | `400` `invalid_grant`, `AADSTS50013` |
| expired | `400` `invalid_grant`, `AADSTS500133` |
| an ID token, or an app-only token (`idtyp: app`) | `400` `invalid_grant`, `AADSTS50013` |
| issued in another tenant | `400` `invalid_grant`, `AADSTS50013` |
| with `validate-user-credentials`: a user who is unknown, disabled or must change password | `400` `invalid_grant`, `AADSTS50013`, `AADSTS50057` or `AADSTS50055` |

Entra does not document the code for an ID token or an app-only assertion, so those are approximations. A
`requested_token_use` other than `on_behalf_of` and the v1.0 token endpoint answer `AADSTS70003`. Consent is
not modelled, so an exchange is never refused for it.

## Refreshing a session

Include `offline_access` in the original authorization request or directory-backed password
request to receive an opaque `refresh_token` at the v2.0 token endpoint. A request without
this scope does not receive one. A code redeemed at the v1.0 token endpoint always receives one.
Synthetic password-grant identities do not receive refresh tokens.
Renew the session without another authorization request:

```bash
curl -s http://localhost:4577/00000000-0000-0000-0000-000000000002/oauth2/v2.0/token \
  -d grant_type=refresh_token \
  -d client_id=11111111-1111-1111-1111-111111111111 \
  --data-urlencode 'refresh_token=<refresh token from the code exchange>'
```

Send the client's secret too when the session used a confidential client and credential
validation is enabled. HTTP Basic and form credentials follow the same policy as other grants.
A code exchange that supplies a secret or assertion, or uses a registered `web.redirectUris`
entry, binds a confidential session. Public-client sessions need no secret.

The response contains a fresh access token and replacement refresh token. `openid` permits a
fresh ID token for the same user, without repeating the authorization request's nonce. MSAL's
`client_info=1` is supported for account caching. An optional `scope` selects the access token's
scopes, including another resource such as Graph after an ARM sign-in. The emulator does not
model consent, so additional scopes are accepted for the same client and user session, except a
permission of a session's own resource that the session never held (see below).
Omitting `scope` uses the original authorization scopes, even after a replacement was issued
for a different resource. A narrowed access token does not remove those default scopes.

A session whose code was for a resource, through a v1.0 `resource` or through scopes redeemed at
v1.0, stays bound to that resource: refreshing it without `scope` at v2.0, or without `resource` at
v1.0, mints a token whose `aud` is that resource with the code's `scp`, minus the OIDC scopes
(`user_impersonation` for a `resource` code, `User.Read` for the Graph code above). At v1.0,
`POST /{tenant}/oauth2/token` with `grant_type=refresh_token` takes an optional `resource`, as
Learn's v1.0 code flow page sends it, for a token for another resource. These match a live probe:
- A token for another resource carries `scp=user_impersonation`, unless the code's scopes named
  permissions of that resource. Live Entra refreshed a Graph session with nine permissions for Key
  Vault and for ARM as `user_impersonation`, and back for Graph with all nine.
- The replacement refresh token keeps the resource the refresh asked for, so the next refresh
  naming no `resource` is for it again.
- A v1.0 refresh returns no `id_token`, even for a session that consented to `openid`.
- A sign-in session refreshes as a sign-in, with no `resource`, `scope` or `not_before`.

These match a live probe of a Graph session with the Microsoft Graph Command Line Tools client:
- A v2.0 refresh whose `scope` names the session's resource, such as the
  `https://storage.azure.com/user_impersonation` its last response reported, stays on that
  resource with every permission the session holds, whichever of them `scope` names, and an
  `id_token` when the session consented to `openid`. Live Entra answered a session holding
  `User.Read Mail.Read` with both, and an `id_token`, for a refresh asking `User.Read` alone and
  no `openid`. The resource's `/.default` keeps every permission too.
- A v2.0 refresh whose `scope` names a permission of that resource the session never held, alone
  or next to held ones, gets 400 `invalid_grant` with AADSTS65001 and `suberror` set to
  `consent_required`, as live Entra answered a permission the user never consented to. The
  refresh token stays usable. The OIDC scopes sent alongside never count, and permissions compare
  without case. A session from a v1.0 `resource` request is never refused, since it holds
  `user_impersonation` only in place of the permissions Entra would have consented.
- Live Entra decides both by the user's consent to the client, not by the session: a session that
  signed in with `User.Read` alone got `Mail.Read` too once the user had consented to it in another
  sign-in. The emulator keeps no consent apart from the session, so it uses what the session holds.
- Other scopes still give a token for the client.
- A v2.0 refresh does not change the resource a later v1.0 refresh without `resource` falls back
  to.

Refresh tokens last 90 days by default, and a replacement starts a new 90-day lifetime. A redirect
URI registered under the application's `spa.redirectUris` instead creates a 24-hour session;
all replacements retain that original deadline. Replacement does not revoke the old token,
matching [Microsoft's refresh-token contract](https://learn.microsoft.com/en-us/entra/identity-platform/refresh-tokens).

Tokens remain bound to the client and resolved tenant that authorized them, and renewal resolves
the same user in that directory. Invalid, revoked, expired or incorrectly bound tokens return
`invalid_grant`. Expiry uses AADSTS700082, or AADSTS700084
for the fixed SPA lifetime. Refresh state uses the existing Entra storage mode and persists only
token digests. Issuance removes expired records at most once a minute, including on the first
issuance after restart. Emulator reset clears all refresh state. Cross-tenant consent, B2B sessions, password-change
revocation and Graph's `revokeSignInSessions` action are not modelled.

**Group membership** for the signed-in user is *not* embedded in the token (no `groups` claim, matching
real Entra's default behavior): call the Graph `getMemberGroups` endpoint instead, see
[`services/graph.md`](graph.md).

## Acquiring a token

=== "Python"

    ```python
    from azure.identity import ClientSecretCredential

    cred = ClientSecretCredential(
        tenant_id="00000000-0000-0000-0000-000000000002",
        client_id="11111111-1111-1111-1111-111111111111",
        client_secret="floci-az-dev-secret",  # any value works unless validate-client-credentials is on
        authority="http://localhost:4577",
    )
    token = cred.get_token("api://resource/.default")
    print(token.token)  # RS256-signed JWT
    ```

=== "curl"

    ```bash
    curl -s http://localhost:4577/00000000-0000-0000-0000-000000000002/oauth2/v2.0/token \
      -d grant_type=client_credentials \
      -d client_id=11111111-1111-1111-1111-111111111111 \
      -d client_secret=floci-az-dev-secret \
      -d scope=api://resource/.default
    ```

## Validating a token

Fetch the JWKS and validate the signature, `iss`, `aud`, and `exp`:

```python
import jwt
from jwt import PyJWKClient

jwks = PyJWKClient("http://localhost:4577/00000000-0000-0000-0000-000000000002/discovery/v2.0/keys")
signing_key = jwks.get_signing_key_from_jwt(token)
claims = jwt.decode(token, signing_key.key, algorithms=["RS256"], audience="api://resource")
```

## Client credential validation

By default the token endpoint accepts any client: an unregistered `client_id` and a wrong secret
both get a token, and the first unregistered `client_id` is logged once at `WARN`. With
`validate-client-credentials: true` the client is checked against the directory instead:

| Request | Response |
|---|---|
| a `client_id` not registered in the tenant | `400` `unauthorized_client`, `AADSTS700016` |
| a user-assigned identity whose `tenantId` is not the request tenant | `400` `unauthorized_client`, `AADSTS700016` |
| a secret that matches none of the app's secrets, or one before its `startDateTime` | `401` `invalid_client`, `AADSTS7000215` |
| a secret that matches but is past its `endDateTime` | `401` `invalid_client`, `AADSTS7000222` |
| `client_credentials` with neither a secret nor a `client_assertion` | `401` `invalid_client`, `AADSTS7000218` |
| user-assigned identity with an invalid assertion or no matching federated credential | `400` `invalid_client`, `AADSTS70021` |
| no `client_id` at all | `400` `invalid_request`, `AADSTS900144` |

The secret may be sent in the form (`client_secret_post`) or in an HTTP Basic header
(`client_secret_basic`). The `password` and `authorization_code` grants need no secret, only a
registered `client_id`. Directory application assertions remain unverified because application federated credentials are not stored. User passwords
are checked separately only when `validate-user-credentials` is enabled. The seeded dev app
(`11111111-...` with `floci-az-dev-secret`) is registered, so it keeps working. Secrets are stored as salted
PBKDF2-HMAC-SHA256 hashes, never in plaintext.

Tenants: `common`, `organizations` and `consumers` act in the default tenant. Any other tenant id
is accepted as it is and served from the default tenant's directory, so the dev app authenticates
under it too.

For a user-assigned identity, validation accepts the `client_assertion` only when its `iss` is the
`issuerURL` of an OIDC-enabled AKS cluster this emulator serves. It then checks the assertion
against the emulator's AKS RS256 key, its expiration and optional `nbf` with 60 seconds of clock
skew. Any other `iss` is refused, including one the local key signed and a federated credential
names. One federated credential must match `iss` and `sub` exactly and include at least one `aud`
value. The audience can be a string or an array. If supplied, `client_assertion_type` must be
`urn:ietf:params:oauth:client-assertion-type:jwt-bearer`. External issuer keys are never fetched.
The access token's `oid` and `sub` are the identity's `principalId`.
See [federated token exchange](managed-identity.md#federated-token-exchange) for an example.
The setting defaults to `false` even with `parity: strict`.

## User credential validation

Set `FLOCI_AZ_SERVICES_ENTRA_VALIDATE_USER_CREDENTIALS=true` (configuration key
`floci-az.services.entra.validate-user-credentials`) to validate password grants against the
directory. This is independent of client credential validation; enable both to check clients too.

Strict password grants require nonblank `username`, `password` and `client_id` values. The client
id may come from HTTP Basic. The username is matched case-insensitively within the resolved
directory. With the built-in tenant resolver, use the configured default tenant or one of its
aliases; arbitrary tenant ids cannot borrow the default directory's passwords.

| Request | Response |
|---|---|
| Missing or blank required field | `400` `invalid_request`, `AADSTS900144` |
| Unknown user, wrong password, missing or malformed password hash | `400` `invalid_grant`, `AADSTS50126` |
| Disabled account (`accountEnabled: false`) | `400` `invalid_grant`, `AADSTS50057` |
| Password change required on next sign-in | `400` `invalid_grant`, `AADSTS50055` |

Provisioned users use their stored object id in `oid`, `sub` and `client_info`, matching code-flow
sign-in and Graph memberships. Unprovisioned users retain synthetic identities when validation
is off. The built-in dev user has no password: use a password-bearing user from the startup seed
for strict ROPC.

V2 password grants for directory users issue a refresh token only for an explicit `offline_access`
scope and a supplied client id. Renewal uses the existing client, tenant and token checks. With
user validation enabled, both password-flow and code-flow refresh sessions also reject disabled
accounts and either forced-password-change flag, returning `invalid_grant`/`AADSTS70000`.
Deleted users are rejected regardless of the setting. With validation off, account status is not checked.

This subset follows the [ROPC grant](https://learn.microsoft.com/en-us/entra/identity-platform/v2-oauth-ropc)
and [passwordProfile](https://learn.microsoft.com/en-us/graph/api/resources/passwordprofile?view=graph-rest-1.0)
contracts. MFA, federation, conditional access and complete password-change revocation are not
modelled. Clearing a forced-change flag permits renewal again; changing a password alone does
not revoke refresh tokens.

## Configuration

```yaml
floci-az:
  services:
    entra:
      enabled: true                 # local OIDC provider (default on)
      default-tenant-id: "00000000-0000-0000-0000-000000000002"
      # issuer:                     # optional override; default {baseUrl}/{tenant}/v2.0
      token-lifetime-seconds: 3599
      validate-tokens: false        # true: ARM requests must carry a valid token (same as parity-overrides.strict-tokens)
      validate-client-credentials: false   # true: check clients, secrets and managed identity assertions
      validate-user-credentials: false     # true: check directory passwords and account status
      # signing-key-path:           # optional; default {storage.persistent-path}/entra
```

| Setting | Env var | Default |
|---|---|---|
| `enabled` | `FLOCI_AZ_SERVICES_ENTRA_ENABLED` | `true` |
| `default-tenant-id` | `FLOCI_AZ_SERVICES_ENTRA_DEFAULT_TENANT_ID` | `00000000-0000-0000-0000-000000000002` |
| `issuer` | `FLOCI_AZ_SERVICES_ENTRA_ISSUER` | _(derived from request)_ |
| `token-lifetime-seconds` | `FLOCI_AZ_SERVICES_ENTRA_TOKEN_LIFETIME_SECONDS` | `3599` |
| `validate-tokens` | `FLOCI_AZ_SERVICES_ENTRA_VALIDATE_TOKENS` | `false` |
| `validate-client-credentials` | `FLOCI_AZ_SERVICES_ENTRA_VALIDATE_CLIENT_CREDENTIALS` | `false` |
| `validate-user-credentials` | `FLOCI_AZ_SERVICES_ENTRA_VALIDATE_USER_CREDENTIALS` | `false` |
| `signing-key-path` | `FLOCI_AZ_SERVICES_ENTRA_SIGNING_KEY_PATH` | `{storage.persistent-path}/entra` |

> `validate-tokens: true` turns on [token verification](arm.md#token-verification) for ARM requests. Data planes
> still accept any Bearer token whatever its value, except Blob, Queue and Table under
> `parity-overrides.strict-storage-access`, which take only tokens this Entra issued for storage
> ([Blob access checks](blob.md#access-checks)), and Key Vault and Managed HSM under
> `parity-overrides.strict-keyvault-access`, which take only tokens this Entra issued for the vault
> ([Key Vault access checks](key-vault.md#access-checks)).

> **Keep `enabled: true` unless you have a reason not to.** The OAuth2 token endpoint
> (`/{tenant}/oauth2/v2.0/token`) is served by this service. Disabling Entra makes that endpoint
> `404`, which breaks the ARM/Terraform and SDK sign-in handshakes that authenticate through it.

## UserInfo

Discovery advertises the request base URL plus `/oidc/userinfo`. Use GET or POST with an authorization-code
access token as `Authorization: Bearer <token>`. The endpoint verifies the local RSA signature,
issuer, expiry, not-before time and audience before reading the selected user from the directory.
`openid` is required; `profile` permits `name`, while `email` permits `email` when present.
`sub` matches the ID token from the same code exchange. `preferred_username` remains in the
ID token and is not returned by UserInfo.

The local authorization-code access token retains these OIDC scopes in `scp`; token response
scope formatting is unchanged. UserInfo accepts the request cloud's Graph endpoint audience,
Graph's application ID and the client audience of local v2 delegated tokens for unregistered resources.
App-only tokens and tokens for other API audiences are
rejected. This endpoint serves directory-backed code-flow users; synthetic password-grant
identities are not directory provisioning. Invalid tokens return a Bearer 401, and missing
`openid` permission returns a Bearer 403. It does not accept external Microsoft tokens.

## Startup directory seed file

Set `FLOCI_AZ_SERVICES_ENTRA_SEED_FILE` (configuration key
`floci-az.services.entra.seed-file`) to a JSON file readable by the Floci-AZ process. This adds
local applications, users, groups and direct memberships without editing the persisted store.
Mount the file into the container and use its container path in the environment variable.

```json
{
  "applications": [{
    "id": "aaaaaaaa-0000-0000-0000-000000000001",
    "appId": "aaaaaaaa-1111-1111-1111-111111111111",
    "displayName": "Local app",
    "clientSecret": "local-development-only"
  }],
  "users": [{
    "id": "bbbbbbbb-0000-0000-0000-000000000001",
    "userPrincipalName": "reader@example.test",
    "displayName": "Local Reader",
    "mail": "reader@example.test",
    "jobTitle": "Analyst",
    "officeLocation": "Building 1",
    "accountEnabled": true,
    "passwordProfile": {
      "password": "local-user-development-only",
      "forceChangePasswordNextSignIn": false
    }
  }],
  "groups": [{
    "id": "cccccccc-0000-0000-0000-000000000001",
    "displayName": "Readers",
    "securityEnabled": true,
    "members": ["bbbbbbbb-0000-0000-0000-000000000001"]
  }]
}
```

The arrays are optional. All object ids are required and unique within the file; use letters,
digits, periods, underscores or hyphens. Applications require `appId`; users require
`userPrincipalName`; groups require `displayName`. Application/user `displayName` defaults to
appId/UPN, `mail` and `clientSecret` are optional, and `securityEnabled` defaults to true.
Users optionally accept boolean `accountEnabled` (default true) and `passwordProfile`, whose
optional fields are a nonblank `password` and the booleans `forceChangePasswordNextSignIn` and
`forceChangePasswordNextSignInWithMfa` (both default false). Omit the profile for browser-only users.
They also accept the profile properties Graph answers on `/v1.0/users` and `/v1.0/me`: the nonblank
strings `givenName`, `surname`, `jobTitle`, `officeLocation`, `mobilePhone` and `preferredLanguage`, and
`businessPhones`, an array with at most one number. An omitted one is `null` there (`[]` for `businessPhones`).
`userType` is `Member` (the default) or `Guest`; Graph answers it only when `$select` names it.
The top-level `tenantId` defaults to `default-tenant-id`. Memberships must reference users or
groups in that tenant, either already present or included in the file. Configure the tenant
resolver appropriately when seeding a directory other than the default.

The whole file is parsed and validated before configured objects are written. Duplicate ids,
alternate-key conflicts, unknown fields and unresolved members fail startup. No file is read
when the setting is absent; the built-in dev seed remains available. Seeding creates missing
objects, with a service principal for each application, and merges memberships; it does not overwrite existing profiles, rotate their secrets
or delete objects or memberships omitted on later starts. Repeat starts do not duplicate links.
Explicit reset also reapplies the seed.

Client secrets and user passwords are hashed by the normal directory writer before persistence.
User profiles store an internal `secretHash` using PBKDF2-HMAC-SHA256, 600000 iterations, a random
16-byte salt and a 32-byte derived key, with both byte arrays encoded as base64. Writing an
existing hash preserves it; writing a new password replaces it. Password profiles and hashes
are excluded from Graph member responses. Protect the seed file itself because its optional
`clientSecret` and `password` values are plaintext. To check seeded clients,
enable `FLOCI_AZ_SERVICES_ENTRA_VALIDATE_CLIENT_CREDENTIALS`. Existing `login_hint` selects
seeded users for authorization-code sign-in, and Graph membership reads use the same records.
This is a startup seed contract, not a directory CRUD or interactive account-picker API.

The Java SDK compatibility suite can exercise these seeded users by setting
`FLOCI_AZ_ENTRA_USERNAME` and `FLOCI_AZ_ENTRA_PASSWORD` for the test process and running
`EntraCompatibilityTest` against an emulator with both validation options enabled. Without
these test overrides, it uses the permissive dev user and an arbitrary password.
