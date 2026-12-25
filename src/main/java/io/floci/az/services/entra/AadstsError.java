package io.floci.az.services.entra;

import java.util.Locale;

/**
 * The catalogue of token-service errors this emulator returns. Each entry fixes the {@code AADSTS}
 * number, the OAuth 2.0 {@code error} code, the HTTP status and the message template, so the same
 * failure always produces the same envelope. The body shape (error, error_description with the
 * {@code AADSTSnnn:} prefix, error_codes, timestamp, trace_id, correlation_id, error_uri, and suberror for
 * an entry that has one) follows {@code entra-docs/docs/identity-platform/reference-error-codes.md};
 * {@link EntraResponses#error} renders it.
 */
public enum AadstsError {

    UNSUPPORTED_ENDPOINT(90014, "invalid_request", 404, "Unsupported Entra endpoint: %s"),
    MISSING_REDIRECT_URI(90014, "invalid_request", 400, "redirect_uri is required"),
    MISSING_CLIENT_ID(90014, "invalid_request", 400, "client_id is required"),
    NO_DEV_USER(90014, "invalid_request", 400, "no dev user available to auto-approve the request"),
    UNSUPPORTED_RESPONSE_TYPE(90014, "unsupported_response_type", 400,
            "response_type '%s' is not supported in this phase"),
    UNSUPPORTED_GRANT_TYPE(70003, "unsupported_grant_type", 400, "grant_type '%s' is not supported in this phase"),
    MISSING_CODE(90014, "invalid_request", 400, "code is required"),
    CODE_INVALID(70000, "invalid_grant", 400, "authorization code is invalid or has already been used"),
    CODE_EXPIRED(70000, "invalid_grant", 400, "authorization code has expired"),
    CODE_TENANT_MISMATCH(70000, "invalid_grant", 400, "authorization code was issued for a different tenant"),
    REDIRECT_URI_MISMATCH(70000, "invalid_grant", 400, "redirect_uri does not match the authorization request"),
    CLIENT_ID_MISMATCH(70000, "invalid_grant", 400, "client_id does not match the authorization request"),
    PKCE_MISMATCH(70000, "invalid_grant", 400, "code_verifier does not match the code_challenge"),
    CODE_UNKNOWN_USER(70000, "invalid_grant", 400, "authorization code does not resolve to a known user"),
    REFRESH_TOKEN_INVALID(70000, "invalid_grant", 400,
            "refresh token is invalid, revoked, or does not match the client, tenant or user"),
    REFRESH_TOKEN_EXPIRED(700082, "invalid_grant", 400, "refresh token has expired due to inactivity"),
    SPA_REFRESH_TOKEN_EXPIRED(700084, "invalid_grant", 400,
            "refresh token was issued to a single-page app and has reached its fixed lifetime"),
    CONSENT_REQUIRED(65001, "invalid_grant", 400,
            "The user or administrator has not consented to use the application with ID '%s' named '%s'. Send an "
                    + "interactive authorization request for this user and resource.", "consent_required"),
    INVALID_SCOPE(70011, "invalid_scope", 400, "The provided value for the input parameter 'scope' is not valid."),
    INVALID_USER_CREDENTIALS(50126, "invalid_grant", 400,
            "Error validating credentials due to invalid username or password."),
    USER_DISABLED(50057, "invalid_grant", 400, "User account is disabled."),
    PASSWORD_CHANGE_REQUIRED(50055, "invalid_grant", 400, "The password has expired and must be changed."),
    MISSING_REQUIRED_PARAMETER(900144, "invalid_request", 400,
            "The request body must contain the following parameter: '%s'."),
    APPLICATION_NOT_FOUND(700016, "unauthorized_client", 400,
            "Application with identifier '%s' was not found in the directory '%s'. This can happen if the "
                    + "application has not been installed by the administrator of the tenant or consented to by "
                    + "any user in the tenant. You may have sent your authentication request to the wrong tenant."),
    NO_MATCHING_FEDERATED_CREDENTIAL(70021, "invalid_client", 400,
            "No matching federated identity record found for presented assertion."),
    INVALID_CLIENT_SECRET(7000215, "invalid_client", 401,
            "Invalid client secret provided. Ensure the secret being sent in the request is the client secret "
                    + "value, not the client secret ID, for a secret added to app '%s'."),
    EXPIRED_CLIENT_SECRET(7000222, "invalid_client", 401,
            "The provided client secret keys for app '%s' are expired. Visit the Azure portal to create new keys "
                    + "for your app or consider using certificate credentials for added security."),
    MISSING_CLIENT_CREDENTIAL(7000218, "invalid_client", 401,
            "The request body must contain the following parameter: 'client_assertion' or 'client_secret'."),
    ASSERTION_INVALID(50013, "invalid_grant", 400, "Assertion failed signature validation."),
    ASSERTION_AUDIENCE_MISMATCH(50013, "invalid_grant", 400,
            "Assertion audience does not match the Client app presenting the assertion."),
    ASSERTION_APP_ONLY(50013, "invalid_grant", 400,
            "Assertion is an app-only token: on-behalf-of exchanges a user's token."),
    ASSERTION_NOT_ACCESS_TOKEN(50013, "invalid_grant", 400,
            "Assertion is not an access token: on-behalf-of exchanges the access token the API was called with."),
    ASSERTION_TENANT_MISMATCH(50013, "invalid_grant", 400, "Assertion was issued by another tenant."),
    ASSERTION_UNKNOWN_USER(50013, "invalid_grant", 400, "Assertion does not resolve to a known user."),
    ASSERTION_EXPIRED(500133, "invalid_grant", 400, "Assertion is not within its valid time range."),
    SERIALISATION_FAILED(50000, "server_error", 500, "serialisation failed");

    private final int code;
    private final String oauthError;
    private final int httpStatus;
    private final String messageTemplate;
    private final String suberror;

    AadstsError(int code, String oauthError, int httpStatus, String messageTemplate) {
        this(code, oauthError, httpStatus, messageTemplate, null);
    }

    AadstsError(int code, String oauthError, int httpStatus, String messageTemplate, String suberror) {
        this.code = code;
        this.oauthError = oauthError;
        this.httpStatus = httpStatus;
        this.messageTemplate = messageTemplate;
        this.suberror = suberror;
    }

    public int code() {
        return code;
    }

    public String oauthError() {
        return oauthError;
    }

    public int httpStatus() {
        return httpStatus;
    }

    public String messageTemplate() {
        return messageTemplate;
    }

    /** The {@code suberror} MSAL reads to choose an interactive retry, or null when live Entra sends none. */
    public String suberror() {
        return suberror;
    }

    /** The human-readable description, without the {@code AADSTSnnn:} prefix and diagnostics. */
    public String message(Object... args) {
        return args.length == 0 ? messageTemplate : String.format(Locale.ROOT, messageTemplate, args);
    }
}
