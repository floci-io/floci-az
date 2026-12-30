package io.floci.az.core;

import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.Response;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;

/**
 * Reads the storage data plane's size-limited bodies (access policies, tags, block lists, queue messages, table entities
 * and the like) without letting a body of any size into memory. Blob content does not go through here.
 *
 * <p>The limits are the largest bodies Azure did not refuse for their size, each refused with one byte more, in a live
 * probe on 2026-12-27 (StorageV2, {@code x-ms-version: 2021-12-02}, declared {@code Content-Length}). They count bytes
 * on the wire, markup and padding included. Chunked bodies were not probed and get the same limits here.
 */
public final class StorageControlBody {

    /** Set Blob Service Properties. */
    public static final int SERVICE_PROPERTIES_LIMIT = 51_200;

    /** Set Container ACL, Set Queue ACL and Set Table ACL. */
    public static final int ACL_LIMIT = 10_000;

    /** Get User Delegation Key. */
    public static final int DELEGATION_KEY_LIMIT = 300;

    /** Set Blob Tags, which Azure refuses with {@code 400 TagsTooLarge} rather than a {@code 413}. */
    public static final int TAGS_LIMIT = 10_240;

    /**
     * Put Message. A message whose text grows past this once escaped is refused although the text itself is within the
     * 64 KiB a message may hold. The size limit of Update Message was not probed.
     */
    public static final int MESSAGE_LIMIT = 131_584;

    /** Create Table and Insert Entity. The size limit of the other entity writes was not probed. */
    public static final int TABLE_JSON_LIMIT = 4 * 1024 * 1024;

    /** Blob Batch, which Azure refuses with a {@code 413} part inside a {@code 202} batch response. */
    public static final int BATCH_LIMIT = 4 * 1024 * 1024;

    /** Put Block List. The probe recorded that a body of this size gets no {@code 413}, not that it was committed. */
    public static final int BLOCK_LIST_LIMIT = 12_800_000;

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
         * error codes</a>, with the message Azurite gives it. The live probe recorded the code, not the message.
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
