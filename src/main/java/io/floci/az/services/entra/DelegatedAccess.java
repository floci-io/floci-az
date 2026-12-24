package io.floci.az.services.entra;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.LinkedHashSet;
import java.util.Optional;
import java.util.Set;

/**
 * The {@code aud} and {@code scp} of a v2.0 delegated access token, which Entra issues for one resource:
 * the one the first scope other than the OIDC ones names.
 * <ul>
 *   <li>OIDC scopes only, or Graph scopes ({@code User.Read},
 *       {@code https://graph.microsoft.com/User.Read}): {@code aud} is Graph's application id, and
 *       {@code scp} the OIDC scopes and the short Graph names.</li>
 *   <li>A registered application, named by its application id or an App ID URI: {@code aud} is its
 *       application id and {@code scp} its short scope names. {@code .default} stands for every scope it
 *       publishes, as consent is not modelled.</li>
 *   <li>Anything else: {@code aud} is the client and {@code scp} the scopes as requested.</li>
 * </ul>
 */
@ApplicationScoped
public class DelegatedAccess {

    private static final String DEFAULT_SCOPE = ".default";

    private final DirectoryReader directory;

    @Inject
    public DelegatedAccess(DirectoryReader directory) {
        this.directory = directory;
    }

    record Claims(String audience, String scp) {
    }

    Claims resolve(String directoryTenantId, String scope, String clientId) {
        Claims unresolved = new Claims(clientId, Scopes.delegatedScopes(scope));
        Set<String> oidc = new LinkedHashSet<>();
        Set<String> requested = new LinkedHashSet<>();
        for (String value : Scopes.values(scope)) {
            if (!Scopes.OIDC_RESERVED.contains(value)) {
                requested.add(value);
            } else if (!"offline_access".equals(value)) {
                oidc.add(value);
            }
        }
        if (requested.isEmpty() && oidc.isEmpty()) {
            return unresolved;
        }
        String resource = requested.isEmpty() ? Scopes.GRAPH_APP_ID : resourceOf(requested.iterator().next());
        if (resource == null) {
            return unresolved;
        }
        if (Scopes.isGraph(resource)) {
            Set<String> scp = new LinkedHashSet<>(oidc);
            for (String value : requested) {
                if (Scopes.isGraph(resourceOf(value))) {
                    addName(scp, value);
                }
            }
            return new Claims(Scopes.GRAPH_APP_ID, join(scp));
        }
        Optional<DirectoryReader.ResourceApplication> application =
                directory.resourceApplication(directoryTenantId, resource);
        if (application.isEmpty()) {
            return unresolved;
        }
        Set<String> scp = new LinkedHashSet<>();
        for (String value : requested) {
            if (!Scopes.sameResource(resource, resourceOf(value))) {
                continue;
            }
            if (value.endsWith("/" + DEFAULT_SCOPE)) {
                scp.addAll(application.get().scopes());
            } else {
                addName(scp, value);
            }
        }
        return new Claims(application.get().appId(), join(scp));
    }

    /** The resource a scope names: Graph for a bare permission, null when the scope is neither form. */
    private static String resourceOf(String scope) {
        if (!scope.contains("/")) {
            return Scopes.GRAPH_APP_ID;
        }
        return Scopes.isPermissionScope(scope) ? scope.substring(0, scope.lastIndexOf('/')) : null;
    }

    private static void addName(Set<String> scp, String scope) {
        String name = scope.substring(scope.lastIndexOf('/') + 1);
        if (!DEFAULT_SCOPE.equals(name)) {
            scp.add(name);
        }
    }

    private static String join(Set<String> values) {
        return values.isEmpty() ? null : String.join(" ", values);
    }
}
