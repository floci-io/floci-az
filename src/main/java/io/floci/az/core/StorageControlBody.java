package io.floci.az.core;

import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.Response;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;

/**
 * Reads the storage data plane's control documents (access policies, tags, block lists and the like), which are small
 * by nature, without letting a body of any size into memory. Blob content and table entities do not go through here.
 *
 * <p>The limits are the emulator's own, set well above the largest valid document of each kind. The size at which
 * Azure refuses each of them has not been probed.
 */
public final class StorageControlBody {

    /**
     * For access policies, tags, service properties, key info, new tables and queue messages. The largest of these is a queue
     * message: 64 KiB of text, at most 384 KiB once every character is escaped.
     */
    public static final int DOCUMENT_LIMIT = 1024 * 1024;

    /** Blob Batch: Azure documents that "the size of the body for a batch request can't exceed 4 MB". */
    public static final int BATCH_LIMIT = 4 * 1024 * 1024;

    /**
     * Put Block List: a blob has at most 50,000 committed blocks, and an ID of 64 bytes, the longest allowed, is 88
     * Base64 characters. In {@code <Uncommitted>} tags that is 115 bytes an entry and 5.75 MB in all, so 16 MiB
     * leaves some 220 bytes an entry for indentation.
     */
    public static final int BLOCK_LIST_LIMIT = 16 * 1024 * 1024;

    private static final int BUFFER_SIZE = 8 * 1024;

    private StorageControlBody() {
    }

    /**
     * The request body, empty when there is none. A {@code Content-Length} over the limit is refused without reading
     * anything; a chunked body is read no further than one byte past the limit.
     *
     * <p>The stream is left open: closing it reads the rest of the upload, which would hold the refusal back until
     * the client had sent all of it. {@link AzureRoutingFilter} drops the rest of a refused upload.
     *
     * @throws TooLargeException when the body is over {@code limit} bytes
     */
    public static byte[] read(AzureRequest request, int limit) throws IOException {
        if (declaredLength(request.headers()) > limit) {
            throw new TooLargeException(limit);
        }
        InputStream body = request.bodyStream();
        if (body == null) {
            return new byte[0];
        }
        // Not readNBytes(limit + 1): it ends with a zero-length read, which Quarkus' request stream answers only once
        // more of the body has arrived.
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        byte[] buffer = new byte[BUFFER_SIZE];
        int count = body.read(buffer, 0, Math.min(BUFFER_SIZE, limit + 1));
        while (count != -1) {
            bytes.write(buffer, 0, count);
            if (bytes.size() > limit) {
                throw new TooLargeException(limit);
            }
            count = body.read(buffer, 0, Math.min(BUFFER_SIZE, limit + 1 - bytes.size()));
        }
        return bytes.toByteArray();
    }

    /** The declared length, or -1 when there is none to go by; the bounded read covers that case. */
    private static long declaredLength(HttpHeaders headers) {
        String value = headers == null ? null : headers.getHeaderString(HttpHeaders.CONTENT_LENGTH);
        if (value == null) {
            return -1;
        }
        try {
            return Long.parseLong(value.trim());
        } catch (NumberFormatException ignored) {
            // Not a length: the body itself is still read no further than the limit.
            return -1;
        }
    }

    /**
     * Not an {@link IOException}, so that a handler's answer to an unreadable or malformed body does not catch it.
     */
    public static final class TooLargeException extends RuntimeException {

        TooLargeException(int limit) {
            super("The request body is over " + limit + " bytes");
        }

        /**
         * {@code 413 RequestBodyTooLarge}, from Azure's
         * <a href="https://learn.microsoft.com/rest/api/storageservices/common-rest-api-error-codes">common storage
         * error codes</a>, with the message Azurite gives it.
         */
        public Response toResponse() {
            return error().toXmlResponse(Response.Status.REQUEST_ENTITY_TOO_LARGE.getStatusCode());
        }

        /** {@link #toResponse()} in the OData envelope of the Table service. */
        public Response toODataResponse() {
            return error().toODataResponse(Response.Status.REQUEST_ENTITY_TOO_LARGE.getStatusCode());
        }

        private static AzureErrorResponse error() {
            return new AzureErrorResponse("RequestBodyTooLarge",
                    "The request body is too large and exceeds the maximum permissible limit.");
        }
    }
}
