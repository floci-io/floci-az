package io.floci.az.services.cosmos;

import java.time.Instant;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;

/**
 * The change feed of a container in latest-version mode: each live item once, at the position of its last write.
 *
 * <p>Every item write stamps the item with the container's next log sequence number (LSN), kept in its stored
 * metadata. A change feed request ({@code GET .../docs} with {@code A-IM: Incremental Feed}) returns the items
 * written after a position, oldest write first, and the response's {@code etag} carries the position to resume
 * from: the LSN of the last item returned, or the container's current LSN when nothing newer exists. The SDKs read
 * the continuation from that header on every page, including a {@code 304 Not Modified}, and the Java SDK parses it
 * as a number (azure-cosmos {@code ChangeFeedStateV1.applyServerResponseContinuation},
 * {@code ChangeFeedProcessorImplBase} lag estimation).
 *
 * <p>Deletes and the versions an item had between two reads are not reported, which is what latest-version mode
 * shows on Azure ({@code ChangeFeedPolicy}). There is one partition key range, so a feed range always covers it.
 */
final class CosmosChangeFeed {

    /** The metadata keys an item's stored object carries. */
    static final String META_LSN = "lsn";
    static final String META_OPERATION = "op";
    static final String OPERATION_CREATE = "create";
    static final String OPERATION_REPLACE = "replace";

    /** Sent by the epkversion change feed processor; its items are wrapped as {current, metadata}. */
    static final String WIRE_FORMAT_HEADER = "x-ms-cosmos-changefeed-wire-format-version";

    /** One live item and the write that put it there. */
    record Change(Map<String, Object> document, long lsn, String operation) {}

    /** A page: the items to return, and the position the response's etag names. */
    record Page(List<Object> items, long continuationLsn) {
        boolean notModified() {
            return items.isEmpty();
        }
    }

    private CosmosChangeFeed() {
    }

    /** Whether a request asks for the change feed rather than a read feed. */
    static boolean isChangeFeedRequest(String aIm) {
        return aIm != null && aIm.trim().toLowerCase().startsWith("incremental feed");
    }

    /**
     * The page a request selects.
     *
     * @param changes      every live item of the container with the write that put it there
     * @param currentLsn   the container's current LSN
     * @param ifNoneMatch  the request's {@code If-None-Match}: absent from the beginning, {@code *} from now, else a
     *                     previous response's etag
     * @param ifModifiedSince the request's {@code If-Modified-Since} (RFC 1123), or null
     * @param partition    the request's partition key filter
     * @param maxItemCount the page size, or zero or less for no limit
     * @param wireFormat   whether to wrap each item as {@code {current, metadata}}
     */
    static Page select(List<Change> changes, long currentLsn, String ifNoneMatch, String ifModifiedSince,
                       Predicate<Map<String, Object>> partition, int maxItemCount, boolean wireFormat) {
        String start = ifNoneMatch == null ? "" : ifNoneMatch.trim();
        if (start.equals("*")) {
            return new Page(List.of(), currentLsn);
        }
        // From the beginning includes position 0: items stored before positions were kept carry none.
        long after = start.isEmpty() ? -1 : parseLsn(start);
        Long modifiedSinceSeconds = parseHttpDate(ifModifiedSince);
        List<Change> selected = changes.stream()
            .filter(change -> change.lsn() > after)
            .filter(change -> modifiedSinceSeconds == null || timestamp(change.document()) >= modifiedSinceSeconds)
            .filter(change -> partition.test(change.document()))
            .sorted(Comparator.comparingLong(Change::lsn))
            .limit(maxItemCount > 0 ? maxItemCount : Long.MAX_VALUE)
            .toList();
        if (selected.isEmpty()) {
            return new Page(List.of(), Math.max(Math.max(after, 0), currentLsn));
        }
        List<Object> items = selected.stream().map(change -> item(change, wireFormat)).toList();
        return new Page(items, selected.getLast().lsn());
    }

    /** The etag header value for a position. */
    static String etag(long lsn) {
        return "\"" + lsn + "\"";
    }

    private static Object item(Change change, boolean wireFormat) {
        Map<String, Object> document = new LinkedHashMap<>(change.document());
        document.put("_lsn", change.lsn());
        if (!wireFormat) {
            return document;
        }
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("lsn", change.lsn());
        metadata.put("crts", timestamp(change.document()));
        metadata.put("operationType", change.operation());
        Map<String, Object> wrapped = new LinkedHashMap<>();
        wrapped.put("current", document);
        wrapped.put("metadata", metadata);
        return wrapped;
    }

    /** A previous etag, quoted or not, weak or not; anything else starts from the beginning. */
    private static long parseLsn(String etag) {
        String value = etag.startsWith("W/") ? etag.substring(2) : etag;
        value = value.replace("\"", "").trim();
        if (value.isEmpty()) {
            return 0;
        }
        try {
            return Long.parseLong(value);
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    private static Long parseHttpDate(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return ZonedDateTime.parse(value.trim(), DateTimeFormatter.RFC_1123_DATE_TIME).toEpochSecond();
        } catch (DateTimeParseException e) {
            return null;
        }
    }

    private static long timestamp(Map<String, Object> document) {
        return document.get("_ts") instanceof Number ts ? ts.longValue() : Instant.EPOCH.getEpochSecond();
    }
}
