package io.floci.az.core.auth;

import io.floci.az.core.AzureRequest;
import io.floci.az.core.cloud.CloudCatalog;
import io.floci.az.core.cloud.CloudProfile;
import io.floci.az.core.cloud.CloudSuffix;

import java.util.HashSet;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;

/**
 * The Bearer token audiences a storage service accepts under {@code parity-overrides.strict-storage-access}: the
 * storage resource {@code https://storage.azure.com}, which Entra uses in every cloud, and the account's own
 * endpoint in the request's cloud, such as {@code https://{account}.blob.core.chinacloudapi.cn} when the request
 * addresses the China cloud. Each value is accepted with or without a trailing slash and compared exactly.
 *
 * <p>The cloud is the one the routing filter resolved for the request; a request without a resolved scope uses the
 * configured default cloud ({@code floci-az.cloud.default}).
 */
public final class StorageAudiences {

    /** The storage resource id; the same in the public, US Government and China clouds. */
    public static final String STORAGE_RESOURCE = "https://storage.azure.com"; // cloud-literal: same storage resource id in every cloud

    private StorageAudiences() {
    }

    /**
     * The audiences for {@code request}, built from its resolved cloud or, when it has none, from
     * {@code defaultCloud}.
     */
    public static Set<String> forRequest(AzureRequest request, String defaultCloud, CloudSuffix... services) {
        return of(cloudOf(request, defaultCloud), request.accountName(), services);
    }

    /**
     * The audiences for {@code account}, which need not be the one the request addresses (a copy source), in the
     * request's resolved cloud or, when it has none, in {@code defaultCloud}.
     */
    public static Set<String> forAccount(AzureRequest request, String defaultCloud, String account,
                                         CloudSuffix... services) {
        return of(cloudOf(request, defaultCloud), account, services);
    }

    /**
     * The audiences for {@code account} in {@code cloud}: the storage resource and the account's endpoint for each
     * of {@code services}. A suffix the cloud leaves unsettled adds nothing. A null account counts as empty.
     */
    public static Set<String> of(CloudProfile cloud, String account, CloudSuffix... services) {
        String name = account == null ? "" : account.toLowerCase(Locale.ROOT);
        Set<String> audiences = new HashSet<>();
        addBoth(audiences, STORAGE_RESOURCE);
        for (CloudSuffix service : services) {
            Optional<String> suffix = cloud.suffix(service);
            if (suffix.isEmpty()) {
                continue;
            }
            addBoth(audiences, "https://" + name + "." + suffix.get());
        }
        return Set.copyOf(audiences);
    }

    private static CloudProfile cloudOf(AzureRequest request, String defaultCloud) {
        if (request.scope() == null) {
            return CloudCatalog.forNameOrPublic(defaultCloud);
        }
        return request.scope().cloud();
    }

    private static void addBoth(Set<String> audiences, String audience) {
        audiences.add(audience);
        audiences.add(audience + "/");
    }
}
