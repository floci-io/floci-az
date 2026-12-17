package io.floci.az.services.monitor;

import io.floci.az.core.AuthContext;
import io.floci.az.core.AuthType;
import io.floci.az.core.AzureRequest;
import io.floci.az.core.JacksonConfig;
import io.floci.az.core.SyntheticHttpHeaders;
import io.floci.az.core.arm.ArmResourceId;
import io.floci.az.core.auth.StorageAccountKeys;
import io.floci.az.services.blob.BlobServiceHandler;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.core.Response;
import org.jboss.logging.Logger;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/**
 * The storage account destination of the Activity Log export: each exported record is appended, as one line of JSON,
 * to the hourly append blob {@code resourceId=/SUBSCRIPTIONS/{SUBSCRIPTION}/y={yyyy}/m={MM}/d={dd}/h={HH}/m=00/PT1H.json}
 * of the {@code insights-activity-logs} container of the setting's storage account, both created on first use. The
 * blob is written through the Blob service's own operations, so it reads back like any other.
 */
@ApplicationScoped
public class ActivityLogStorageExport {

    static final String CONTAINER = "insights-activity-logs";
    private static final Logger LOG = Logger.getLogger(ActivityLogStorageExport.class);
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final DateTimeFormatter HOUR =
        DateTimeFormatter.ofPattern("'y='yyyy'/m='MM'/d='dd'/h='HH'/m=00'").withZone(ZoneOffset.UTC);
    private static final String STORAGE_ACCOUNTS = "Microsoft.Storage/storageAccounts";

    private final BlobServiceHandler blobs;

    @Inject
    public ActivityLogStorageExport(BlobServiceHandler blobs) {
        this.blobs = blobs;
    }

    /** The blob an entry of {@code subscriptionId} at {@code time} is appended to. */
    static String blobName(String subscriptionId, Instant time) {
        return "resourceId=/SUBSCRIPTIONS/" + subscriptionId.toUpperCase(Locale.ROOT) + "/" + HOUR.format(time)
            + "/PT1H.json";
    }

    /**
     * The storage account a setting's {@code storageAccountId} names, or empty when it names none. An ARM id is
     * case-insensitive and an account name is lowercase letters and digits only, so an id in any case names the
     * lowercase account.
     */
    static Optional<String> accountName(String storageAccountId) {
        return ArmResourceId.parse(storageAccountId)
            .filter(id -> STORAGE_ACCOUNTS.equalsIgnoreCase(id.typePath()))
            .map(id -> id.name().toLowerCase(Locale.ROOT));
    }

    /**
     * Appends {@code exported}'s record to its hourly blob in the storage account {@code storageAccountId}; nothing
     * while Blob Storage is disabled, whose data no client could read.
     */
    synchronized void deliver(String storageAccountId, ActivityLogExport.Exported exported) {
        if (!blobs.enabled("blob")) {
            return;
        }
        Optional<String> account = accountName(storageAccountId);
        if (account.isEmpty() || exported.event().subscriptionId() == null) {
            return;
        }
        String blob = blobName(exported.event().subscriptionId(), exported.event().eventTimestamp());
        byte[] line = (json(exported.record()) + "\n").getBytes(StandardCharsets.UTF_8);
        // The container and the blob exist after their first entry: the create-only writes answer 409 then.
        send(account.get(), "PUT", CONTAINER, Map.of("restype", "container"), Map.of(), new byte[0]);
        send(account.get(), "PUT", CONTAINER + "/" + blob, Map.of(),
            Map.of("x-ms-blob-type", "AppendBlob", "If-None-Match", "*"), new byte[0]);
        Response appended = send(account.get(), "PUT", CONTAINER + "/" + blob, Map.of("comp", "appendblock"),
            Map.of(), line);
        if (appended.getStatus() / 100 != 2) {
            LOG.warnf("Activity Log export: appending to %s/%s/%s answered %d", account.get(), CONTAINER, blob,
                appended.getStatus());
        }
    }

    private Response send(String account, String method, String path, Map<String, String> query,
                          Map<String, String> headers, byte[] body) {
        Map<String, String> requestHeaders = new LinkedHashMap<>(headers);
        requestHeaders.put("Content-Length", String.valueOf(body.length));
        InputStream stream = new ByteArrayInputStream(body);
        return blobs.handle(new AzureRequest(method, account, "blob", path, new SyntheticHttpHeaders(requestHeaders),
            stream, query, Map.of(), trustedAccess(account), false));
    }

    /**
     * Azure Monitor writes to the account as a trusted service, which the account's logs report as Shared Key
     * authorization ("If you have disabled shared key access and you are seeing Shared Key authorization reported in
     * the diagnostic logs, this indicates that trusted access is being used to access storage."), so the writes pass
     * {@code strict-storage-access} as an account key's signature does.
     */
    private static AuthContext trustedAccess(String account) {
        return new AuthContext(account, AuthType.SHARED_KEY, true, Optional.empty(),
            Optional.of(StorageAccountKeys.KEY_NAMES.getFirst()), Optional.empty());
    }

    private static String json(Object value) {
        try {
            return MAPPER.writeValueAsString(value);
        } catch (JacksonException e) {
            throw new IllegalStateException(e);
        }
    }
}
