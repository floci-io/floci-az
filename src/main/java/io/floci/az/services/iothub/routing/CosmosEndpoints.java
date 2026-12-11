package io.floci.az.services.iothub.routing;

import java.net.URI;
import java.net.URISyntaxException;
import java.util.Locale;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Which floci-az Cosmos DB account a routing endpoint's {@code endpointUri} names. Two forms name one, and no other
 * does; neither is ever reached over the network:
 * <ul>
 *   <li>Azure's, {@code https://{account}.documents.azure.com/} with or without {@code :443}, as a live hub reads
 *       its endpoint back, or the Cosmos DB suffix of the hub's own cloud ({@code documents.azure.us}, ...).</li>
 *   <li>floci-az's own, {@code http(s)://{host}[:port]/{account}-cosmos/}: the {@code documentEndpoint} floci-az's
 *       Cosmos DB accounts answer, which Terraform's {@code azurerm_cosmosdb_account.endpoint} and
 *       {@code az cosmosdb show} hand on. The host is not checked: whatever name reached floci-az, the account is
 *       the local one.</li>
 * </ul>
 * Account names are matched ignoring case, as the data plane keeps an account under its lower-case name.
 */
public final class CosmosEndpoints {

    /** A Cosmos DB account name: Azure allows lower-case letters, digits and hyphens. */
    private static final Pattern ACCOUNT = Pattern.compile("[A-Za-z0-9](?:[A-Za-z0-9-]*[A-Za-z0-9])?");
    /**
     * floci-az's own data-plane path: any account name floci-az's Cosmos DB accepts, 3 to 50 letters, digits and
     * hyphens ({@code CosmosArmSurface.ACCOUNT_NAME}), a leading or trailing hyphen included where an Azure host name,
     * a DNS label, allows none.
     */
    private static final Pattern FLOCI_PATH = Pattern.compile("/([A-Za-z0-9-]{3,50})-cosmos/?");
    private static final int HTTPS_PORT = 443;

    private CosmosEndpoints() {
    }

    /** Whether {@code uri} is floci-az's own URL of an account, {@code http(s)://{host}/{account}-cosmos/}. */
    public static boolean isFlociForm(String uri) {
        return flociAccount(uri).isPresent();
    }

    /**
     * The local account {@code uri} names, lower-cased, or empty when it names none: Azure's form with
     * {@code cosmosSuffix}, the suffix of the hub's cloud (empty when the cloud has none), or floci-az's form.
     */
    public static Optional<String> account(String uri, Optional<String> cosmosSuffix) {
        Optional<String> local = flociAccount(uri);
        if (local.isPresent() || cosmosSuffix.isEmpty()) {
            return local;
        }
        Optional<URI> parsed = parse(uri);
        if (parsed.isEmpty() || !"https".equalsIgnoreCase(parsed.get().getScheme())
                || parsed.get().getHost() == null || !bare(parsed.get())
                || (parsed.get().getPort() != -1 && parsed.get().getPort() != HTTPS_PORT)) {
            return Optional.empty();
        }
        String host = parsed.get().getHost().toLowerCase(Locale.ROOT);
        String suffix = "." + cosmosSuffix.get().toLowerCase(Locale.ROOT);
        if (!host.endsWith(suffix)) {
            return Optional.empty();
        }
        String account = host.substring(0, host.length() - suffix.length());
        return ACCOUNT.matcher(account).matches() ? Optional.of(account) : Optional.empty();
    }

    private static Optional<String> flociAccount(String uri) {
        Optional<URI> parsed = parse(uri);
        if (parsed.isEmpty() || parsed.get().getHost() == null || parsed.get().getRawQuery() != null
                || parsed.get().getRawFragment() != null || parsed.get().getRawPath() == null) {
            return Optional.empty();
        }
        String scheme = parsed.get().getScheme();
        if (!"http".equalsIgnoreCase(scheme) && !"https".equalsIgnoreCase(scheme)) {
            return Optional.empty();
        }
        Matcher path = FLOCI_PATH.matcher(parsed.get().getRawPath());
        return path.matches() ? Optional.of(path.group(1).toLowerCase(Locale.ROOT)) : Optional.empty();
    }

    /** Whether {@code uri} has no path beyond {@code /}, no query and no fragment, as an account's URL has. */
    private static boolean bare(URI uri) {
        String path = uri.getRawPath();
        return (path == null || path.isEmpty() || path.equals("/")) && uri.getRawQuery() == null
                && uri.getRawFragment() == null;
    }

    private static Optional<URI> parse(String uri) {
        if (uri == null) {
            return Optional.empty();
        }
        try {
            return Optional.of(new URI(uri.trim()));
        } catch (URISyntaxException e) {
            return Optional.empty();
        }
    }
}
