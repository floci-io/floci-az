package io.floci.az.services.entra;

import io.floci.az.services.entra.SecretHasher.SecretHash;
import io.floci.core.json.CoreJackson;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;

/**
 * Typed, read-only views of {@link GraphDirectoryStore} for the token service and Graph. Callers
 * get records with named fields; the JSON property names live here and in the store only.
 */
@ApplicationScoped
public class DirectoryReader {

    private static final Logger LOG = Logger.getLogger(DirectoryReader.class);

    private final GraphDirectoryStore store;
    private final ObjectMapper mapper = CoreJackson.jsonMapper();

    @Inject
    public DirectoryReader(GraphDirectoryStore store) {
        this.store = store;
    }

    public record DirectoryUser(String id, String tenantId, String userPrincipalName, String displayName,
                                String mail, boolean accountEnabled, boolean passwordChangeRequired) {
    }

    public record DirectoryGroup(String id, String tenantId, String displayName, boolean securityEnabled) {
    }

    public record DirectoryApplication(String id, String tenantId, String appId, String displayName,
                                       List<PasswordCredential> passwordCredentials) {
    }

    public record DirectoryServicePrincipal(String id, String tenantId, String appId, String displayName) {
    }

    /**
     * One client secret of an application: a PBKDF2 hash, or the plaintext a legacy flat entry
     * still holds until the application is next written.
     */
    public record PasswordCredential(String keyId, String hint, SecretHash hash, String legacySecretText,
                                     Instant startDateTime, Instant endDateTime) {

        /** Whether the credential is usable at {@code now}: on or after its start, before its end; an absent bound does not limit it. */
        public boolean validAt(Instant now) {
            return (startDateTime == null || !now.isBefore(startDateTime)) && (endDateTime == null || now.isBefore(endDateTime));
        }

        /** Whether {@code now} is past the credential's end. */
        public boolean expired(Instant now) {
            return endDateTime != null && !now.isBefore(endDateTime);
        }

        /** Whether {@code candidate} is this credential's secret. */
        public boolean matches(String candidate) {
            if (hash != null) {
                return SecretHasher.matches(hash, candidate);
            }
            return SecretHasher.matchesPlaintext(legacySecretText, candidate);
        }
    }

    public Optional<DirectoryUser> user(String tenantId, String id) {
        return store.get(tenantId, DirectoryEntitySet.USERS, id).map(DirectoryReader::toUser);
    }

    public Optional<DirectoryUser> userByPrincipalName(String tenantId, String userPrincipalName) {
        return store.findByAlternateKey(tenantId, DirectoryEntitySet.USERS, "userPrincipalName", userPrincipalName)
                .map(DirectoryReader::toUser);
    }

    /**
     * The user {@code loginHint} names: by {@code userPrincipalName}, or else by {@code mail}, since a guest's principal
     * name is a {@code #EXT#} one and the guest signs in with their own address. An address several users share names
     * none of them.
     */
    Optional<DirectoryUser> userByLoginHint(String tenantId, String loginHint) {
        Optional<DirectoryUser> named = userByPrincipalName(tenantId, loginHint);
        if (named.isPresent()) {
            return named;
        }
        String address = loginHint.toLowerCase(Locale.ROOT);
        List<DirectoryObject> addressed = store.list(tenantId, DirectoryEntitySet.USERS).stream()
                .filter(user -> user.text("mail") != null && address.equals(user.text("mail").toLowerCase(Locale.ROOT)))
                .toList();
        if (addressed.size() > 1) {
            LOG.warnv("Entra: login_hint matches the mail of {0} users, so it names none of them; use a "
                    + "userPrincipalName", addressed.size());
            return Optional.empty();
        }
        return addressed.stream().findFirst().map(DirectoryReader::toUser);
    }

    /** Verifies a user's password without exposing the stored hash in the public user view. */
    boolean userPasswordMatches(String tenantId, String userId, String candidate) {
        return store.get(tenantId, DirectoryEntitySet.USERS, userId)
                .map(user -> SecretHasher.matches(secretHash(user,
                        user.props().path(GraphDirectoryStore.PASSWORD_PROFILE).get(GraphDirectoryStore.SECRET_HASH)),
                        candidate))
                .orElse(false);
    }

    public Optional<DirectoryGroup> group(String tenantId, String id) {
        return store.get(tenantId, DirectoryEntitySet.GROUPS, id).map(DirectoryReader::toGroup);
    }

    /** The groups {@code memberId} directly belongs to. No nested-group transitivity yet. */
    public Set<String> memberGroupIds(String tenantId, String memberId) {
        return store.linkSources(tenantId, GraphDirectoryStore.MEMBERS, memberId);
    }

    public Optional<DirectoryApplication> applicationByAppId(String tenantId, String appId) {
        return store.findByAlternateKey(tenantId, DirectoryEntitySet.APPLICATIONS, "appId", appId)
                .map(this::toApplication);
    }

    /** An application as a token's resource: its {@code appId} and the values of its enabled delegated scopes. */
    record ResourceApplication(String appId, List<String> scopes) {
    }

    /**
     * The application {@code resource} names, by its {@code appId} or one of its {@code identifierUris}, compared
     * without case or a trailing slash. An {@code appId} comes first, whatever URIs other applications hold.
     */
    Optional<ResourceApplication> resourceApplication(String tenantId, String resource) {
        DirectoryObject byUri = null;
        for (DirectoryObject app : store.list(tenantId, DirectoryEntitySet.APPLICATIONS)) {
            if (sameResource(resource, app.text("appId"))) {
                return Optional.of(resourceApplication(app));
            }
            for (JsonNode uri : app.props().path("identifierUris")) {
                if (byUri == null && uri.isString() && sameResource(resource, uri.asString())) {
                    byUri = app;
                }
            }
        }
        return Optional.ofNullable(byUri).map(DirectoryReader::resourceApplication);
    }

    private static ResourceApplication resourceApplication(DirectoryObject app) {
        List<String> scopes = new ArrayList<>();
        for (JsonNode scope : app.props().path("api").path("oauth2PermissionScopes")) {
            String value = textOrNull(scope, "value");
            if (value != null && scope.path("isEnabled").asBoolean(true)) {
                scopes.add(value);
            }
        }
        return new ResourceApplication(app.text("appId"), List.copyOf(scopes));
    }

    /** Whether two resource names are the same one: compared without case or a trailing slash. */
    public static boolean sameResource(String a, String b) {
        return a != null && b != null && withoutTrailingSlash(a).equalsIgnoreCase(withoutTrailingSlash(b));
    }

    private static String withoutTrailingSlash(String value) {
        return value.endsWith("/") ? value.substring(0, value.length() - 1) : value;
    }

    boolean hasRedirectUri(String tenantId, String appId, String platform, String redirectUri) {
        return store.findByAlternateKey(tenantId, DirectoryEntitySet.APPLICATIONS, "appId", appId)
                .map(app -> {
                    for (JsonNode uri : app.props().path(platform).path("redirectUris")) {
                        if (uri.isString() && uri.asString().equals(redirectUri)) {
                            return true;
                        }
                    }
                    return false;
                }).orElse(false);
    }

    /** Every redirect URI the application registered, on any platform; empty for an unknown application. */
    List<String> redirectUris(String tenantId, String appId) {
        List<String> uris = new ArrayList<>();
        store.findByAlternateKey(tenantId, DirectoryEntitySet.APPLICATIONS, "appId", appId).ifPresent(app -> {
            for (String platform : List.of("web", "spa", "publicClient")) {
                for (JsonNode uri : app.props().path(platform).path("redirectUris")) {
                    if (uri.isString()) {
                        uris.add(uri.asString());
                    }
                }
            }
        });
        return uris;
    }

    /** The service principal whose object id is {@code id}. */
    public Optional<DirectoryServicePrincipal> servicePrincipal(String tenantId, String id) {
        return store.get(tenantId, DirectoryEntitySet.SERVICE_PRINCIPALS, id).map(DirectoryReader::toServicePrincipal);
    }

    public Optional<DirectoryServicePrincipal> servicePrincipalByAppId(String tenantId, String appId) {
        return store.findByAlternateKey(tenantId, DirectoryEntitySet.SERVICE_PRINCIPALS, "appId", appId)
                .map(DirectoryReader::toServicePrincipal);
    }

    private static DirectoryUser toUser(DirectoryObject object) {
        JsonNode profile = object.props().path(GraphDirectoryStore.PASSWORD_PROFILE);
        return new DirectoryUser(object.id(), object.tenantId(), object.text("userPrincipalName"),
                object.text("displayName"), object.text("mail"), object.props().path("accountEnabled").asBoolean(true),
                profile.path("forceChangePasswordNextSignIn").asBoolean(false)
                        || profile.path("forceChangePasswordNextSignInWithMfa").asBoolean(false));
    }

    private static DirectoryGroup toGroup(DirectoryObject object) {
        return new DirectoryGroup(object.id(), object.tenantId(), object.text("displayName"),
                object.props().path("securityEnabled").asBoolean(false));
    }

    private DirectoryApplication toApplication(DirectoryObject object) {
        List<PasswordCredential> credentials = new ArrayList<>();
        for (JsonNode credential : object.props().path(GraphDirectoryStore.PASSWORD_CREDENTIALS)) {
            credentials.add(new PasswordCredential(textOrNull(credential, "keyId"), textOrNull(credential, "hint"),
                    secretHash(object, credential.get(GraphDirectoryStore.SECRET_HASH)),
                    textOrNull(credential, GraphDirectoryStore.SECRET_TEXT),
                    instantOrNull(credential, "startDateTime"), instantOrNull(credential, "endDateTime")));
        }
        return new DirectoryApplication(object.id(), object.tenantId(), object.text("appId"),
                object.text("displayName"), List.copyOf(credentials));
    }

    /** A stored ISO 8601 date-time, or null when absent or unreadable (a legacy entry without bounds). */
    private static Instant instantOrNull(JsonNode node, String property) {
        String text = textOrNull(node, property);
        try {
            return text == null ? null : Instant.parse(text);
        } catch (DateTimeParseException e) {
            return null;
        }
    }

    private static DirectoryServicePrincipal toServicePrincipal(DirectoryObject object) {
        return new DirectoryServicePrincipal(object.id(), object.tenantId(), object.text("appId"),
                object.text("displayName"));
    }

    private SecretHash secretHash(DirectoryObject object, JsonNode node) {
        if (node == null || node.isNull()) {
            return null;
        }
        try {
            return mapper.treeToValue(node, SecretHash.class);
        } catch (JacksonException e) {
            LOG.warnv("Entra: directory object {0} has an unreadable secret hash; that secret will never match",
                    object.id());
            return null;
        }
    }

    private static String textOrNull(JsonNode node, String property) {
        JsonNode value = node.get(property);
        return value == null || value.isNull() || !value.isValueNode() ? null : value.asString();
    }
}
