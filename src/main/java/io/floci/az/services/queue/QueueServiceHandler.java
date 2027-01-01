package io.floci.az.services.queue;

import io.floci.az.config.EmulatorConfig;
import io.floci.az.core.AzureErrorResponse;
import io.floci.az.core.AzureRequest;
import io.floci.az.core.AzureServiceHandler;
import io.floci.az.core.ServiceRoutes;
import io.floci.az.core.SignedIdentifiers;
import io.floci.az.core.StorageControlBody;
import io.floci.az.core.StoredObject;
import io.floci.az.core.XmlMappers;
import io.floci.az.core.XmlUtils;
import io.floci.az.core.auth.AuthenticationFailed;
import io.floci.az.core.auth.StorageAccessRefusal;
import io.floci.az.core.auth.StorageAccountGate;
import io.floci.core.lifecycle.Resettable;
import io.floci.core.storage.StorageBackend;
import io.floci.core.storage.StorageFactory;
import io.floci.core.xml.XmlBuilder;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import org.jboss.logging.Logger;
import tools.jackson.core.JacksonException;
import tools.jackson.dataformat.xml.XmlMapper;

import javax.xml.namespace.QName;
import javax.xml.stream.XMLEventReader;
import javax.xml.stream.XMLStreamException;
import javax.xml.stream.events.StartElement;
import javax.xml.stream.events.XMLEvent;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Collectors;

@ApplicationScoped
public class QueueServiceHandler implements AzureServiceHandler, Resettable {

    private static final Logger LOGGER = Logger.getLogger(QueueServiceHandler.class);
    private static final AtomicLong SEND_SEQUENCE = new AtomicLong();
    private static final DateTimeFormatter RFC1123_DATE_TIME = DateTimeFormatter
            .ofPattern("EEE, dd MMM yyyy HH:mm:ss 'GMT'", Locale.US)
            .withZone(ZoneId.of("GMT"));

    private static final String NS_PREFIX = "__ns__:";
    private static final Set<String> SERVICE_COMPS = Set.of("list", "properties", "stats");
    private static final Set<String> QUEUE_COMPS = Set.of("acl", "metadata");
    /** The {@code Allow} header of a 405 on a queue: GET is listed although a GET with no comp is refused. */
    private static final String QUEUE_ALLOWED_VERBS = "GET,HEAD,PUT,DELETE";
    private static final String MESSAGE_ALLOWED_VERBS = "DELETE";
    private static final StoredObject NS_SENTINEL =
            new StoredObject("", new byte[0], Map.of(), Instant.EPOCH, "");
    private static final long DEFAULT_MESSAGE_TTL_SECONDS = 604800;
    private static final long DEFAULT_VISIBILITY_TIMEOUT_SECONDS = 30;
    private static final long MAX_VISIBILITY_TIMEOUT_SECONDS = 604800;
    // Below this, a stored _visibleAt predates epoch-millis storage and is in epoch seconds.
    private static final long LEGACY_EPOCH_SECONDS_CEILING = 100_000_000_000L;
    private static final String NEVER_EXPIRES = "Fri, 31 Dec 9999 23:59:59 GMT";
    // Permission letters a queue's stored access policy may grant: read, add, update, process.
    private static final String QUEUE_SAS_PERMISSIONS = "raup";
    private static final int MESSAGE_LOCK_COUNT = 64;
    private static final QName QUEUE_MESSAGE = new QName("QueueMessage");
    private static final QName MESSAGE_TEXT = new QName("MessageText");

    private final StorageBackend<String, StoredObject> store;
    private final XmlMapper xmlMapper = XmlMappers.xmlMapperBuilder().build();

    private final EmulatorConfig config;
    private final QueueAccessGate accessGate;
    private final StorageAccountGate accountGate;
    // Set Queue Metadata and Set Queue ACL each rewrite one half of the queue record; serialise them
    // so neither drops the other's half. Create and delete take the same lock, so a rewrite cannot
    // bring back a queue deleted between its read and its write. An account's sweep takes it too, so a write
    // asks the account gate under it, or under the message lock for a message.
    private final Object queueRecordLock = new Object();

    // Every step that reads a queue's messages and then writes or removes them holds the queue's message
    // lock. The store has no compare-and-set, so without it two receives both see one message as visible
    // and both return it, and a receive can write back a message that Delete or Clear Messages removed
    // after the receive read it. A queue always maps to the same one of a fixed set of locks, so the set
    // does not grow with the queues that come and go; two queues that share a lock only wait for each other.
    private final Object[] messageLocks = new Object[MESSAGE_LOCK_COUNT];

    @Inject
    public QueueServiceHandler(StorageFactory storageFactory, EmulatorConfig config, QueueAccessGate accessGate,
                               StorageAccountGate accountGate) {
        this.config = config;
        this.accountGate = accountGate;
        this.accessGate = accessGate;
        this.store = storageFactory.create("queue");
        Arrays.setAll(messageLocks, i -> new Object());
    }

    @Override
    public String getServiceType() {
        return "queue";
    }

    @Override
    public boolean enabled(String serviceType) {
        return config.services().queue().enabled();
    }


    @Override

    public ServiceRoutes routes() {
        return ServiceRoutes.builder()
                .host(".queue.core.windows.net")
                .account("-queue", "queue")
                .build();

    }

    /** Whether the request is Get Queue Service Stats ({@code GET ?restype=service&comp=stats} on the service). */
    static boolean isGetServiceStats(String method, Map<String, String> query) {
        return "GET".equalsIgnoreCase(method)
                && "service".equals(query.get("restype"))
                && "stats".equals(query.get("comp"));
    }

    /**
     * Get Queue Service Stats exists only on the secondary endpoint of a geo-redundant account. floci-az has one
     * endpoint, which acts as the primary, and Azure's primary answers the request this way for any credential
     * (live probe, 2026-12-13).
     */
    private static Response serviceStatsOnPrimary() {
        return invalidComp("stats");
    }

    /** Whether a service-level request names a {@code comp} other than list, properties or stats. */
    static boolean hasUnknownServiceComp(Map<String, String> query) {
        String comp = query.get("comp");
        return comp != null && !SERVICE_COMPS.contains(comp);
    }

    /** Whether the queue-level request names a {@code comp} other than {@code acl} or {@code metadata}. */
    static boolean hasUnknownQueueComp(Map<String, String> query) {
        String comp = query.get("comp");
        return comp != null && !QUEUE_COMPS.contains(comp);
    }

    /**
     * Whether a request at the service names no Queue operation: it has no {@code comp}, or names {@code
     * comp=properties} without {@code restype=service}. Azure answers {@code 400 InvalidQueryParameterValue} naming
     * {@code comp}, with the value the request gave or an empty one (live probe 2026-12-15).
     */
    static boolean namesNoServiceOperation(Map<String, String> query) {
        String comp = query.get("comp");
        if (comp == null) {
            return true;
        }
        return "properties".equals(comp) && !"service".equals(query.get("restype"));
    }

    /**
     * Whether a request on a queue with no {@code comp} uses a verb other than PUT (Create Queue) or DELETE (Delete
     * Queue). Azure answers {@code 405 UnsupportedHttpVerb}, GET and HEAD included (live probe 2026-12-15).
     */
    static boolean isUnsupportedQueueVerb(String method, Map<String, String> query) {
        if (query.get("comp") != null) {
            return false;
        }
        return !"PUT".equalsIgnoreCase(method) && !"DELETE".equalsIgnoreCase(method);
    }

    /**
     * Whether a request under a queue's {@code /messages} uses a verb Azure answers {@code 405 UnsupportedHttpVerb}:
     * GET on one message, whatever follows its id, or PATCH on the messages (live probe 2026-12-15).
     */
    static boolean isUnsupportedMessagesVerb(String method, boolean onOneMessage) {
        if (onOneMessage) {
            return "GET".equalsIgnoreCase(method);
        }
        return "PATCH".equalsIgnoreCase(method);
    }

    /** {@code 405 UnsupportedHttpVerb} with the {@code Allow} header Azure sends for the resource. */
    private static Response unsupportedHttpVerb(String allow) {
        return unsupportedHttpVerbBuilder().header("Allow", allow).build();
    }

    /** {@code 405 UnsupportedHttpVerb} on a queue's messages, where the live probe recorded no {@code Allow}. */
    private static Response unsupportedHttpVerb() {
        return unsupportedHttpVerbBuilder().build();
    }

    // The message is Learn's, from the common REST API error codes; the probe recorded only the code.
    private static Response.ResponseBuilder unsupportedHttpVerbBuilder() {
        String body = new XmlBuilder()
                .raw("<?xml version=\"1.0\" encoding=\"utf-8\"?>")
                .start("Error")
                .elem("Code", "UnsupportedHttpVerb")
                .elem("Message", "The resource doesn't support the specified HTTP verb.")
                .end("Error")
                .build();
        return Response.status(Response.Status.METHOD_NOT_ALLOWED)
                .type(MediaType.APPLICATION_XML)
                .header("x-ms-error-code", "UnsupportedHttpVerb")
                .entity(body);
    }

    /**
     * A queue-level request with a {@code comp} the service does not know: Azure answers {@code 400 InvalidUri} for
     * any credential rather than running Create Queue or another operation (live probe 2026-12-13, a PUT).
     */
    private static Response invalidUri() {
        return invalidUri(null);
    }

    /**
     * {@code 400 InvalidUri}. A path under a queue other than {@code /messages} gets it naming the path in {@code
     * UriPath} (live probe 2026-12-15); {@code UriPath} is left out when it is null.
     */
    private static Response invalidUri(String uriPath) {
        String body = new XmlBuilder()
                .raw("<?xml version=\"1.0\" encoding=\"utf-8\"?>")
                .start("Error")
                .elem("Code", "InvalidUri")
                .elem("Message", "The requested URI does not represent any resource on the server.")
                .elem("UriPath", uriPath)
                .end("Error")
                .build();
        return Response.status(Response.Status.BAD_REQUEST)
                .type(MediaType.APPLICATION_XML)
                .header("x-ms-error-code", "InvalidUri")
                .entity(body)
                .build();
    }

    /**
     * {@code 400 InvalidQueryParameterValue} naming the {@code comp}: Azure's answer at the service to an unknown
     * {@code comp}, and to Get Queue Service Stats on the primary, for any credential (live probe 2026-12-13).
     */
    private static Response invalidComp(String comp) {
        String body = new XmlBuilder()
                .raw("<?xml version=\"1.0\" encoding=\"utf-8\"?>")
                .start("Error")
                .elem("Code", "InvalidQueryParameterValue")
                .elem("Message", "Value for one of the query parameters specified in the request URI is invalid.")
                .elem("QueryParameterName", "comp")
                .elem("QueryParameterValue", comp)
                .end("Error")
                .build();
        return Response.status(Response.Status.BAD_REQUEST)
                .type(MediaType.APPLICATION_XML)
                .header("x-ms-error-code", "InvalidQueryParameterValue")
                .entity(body)
                .build();
    }

    @Override
    public Response handle(AzureRequest request) {
        return handleAdmitted(request.withStorageAdmission(accountGate.admit(request.accountName())));
    }

    private Response handleAdmitted(AzureRequest request) {
        String path = request.resourcePath();
        String method = request.method();
        Map<String, String> query = request.queryParams();

        LOGGER.infof("QueueService handling: %s %s", method, path);

        Response response;
        Optional<StorageAccessRefusal> refusal = accessGate.refusal(request, queue -> storedPolicies(request, queue));
        // Behind the switch: without it, floci-az has always served a SAS outside its time window here.
        if (config.strictStorageKeys() && request.authContext() != null && !request.authContext().isValid()) {
            response = AuthenticationFailed.xml(request.authContext().failureDetail());
        } else if (refusal.isPresent()) {
            response = refusal.get().toXml();
        } else if (path.isEmpty() || path.equals("/")) {
            response = serviceResponse(request, method, query);
        } else {
            response = queueResponse(request, method, query, path);
        }

        // An AuthenticationFailed carries the request id its message names.
        String requestId = Objects.requireNonNullElseGet(
                response.getHeaderString("x-ms-request-id"), () -> UUID.randomUUID().toString());
        return Response.fromResponse(response)
                .header("x-ms-request-id", null)
                .header("x-ms-request-id", requestId)
                .header("x-ms-version", request.headers().getHeaderString("x-ms-version"))
                .header("Date", RFC1123_DATE_TIME.format(Instant.now()))
                .build();
    }

    private Response serviceResponse(AzureRequest request, String method, Map<String, String> query) {
        if (isGetServiceStats(method, query)) {
            return serviceStatsOnPrimary();
        }
        if (hasUnknownServiceComp(query)) {
            return invalidComp(query.get("comp"));
        }
        if (namesNoServiceOperation(query)) {
            return invalidComp(Objects.requireNonNullElse(query.get("comp"), ""));
        }
        if ("GET".equalsIgnoreCase(method) && "list".equals(query.get("comp"))) {
            return listQueues(request);
        }
        if (!"properties".equals(query.get("comp"))) {
            return notImplemented();
        }
        if ("GET".equalsIgnoreCase(method) || "HEAD".equalsIgnoreCase(method)) {
            return getQueueServiceProperties();
        }
        if ("PUT".equalsIgnoreCase(method)) {
            return Response.accepted().build();
        }
        return notImplemented();
    }

    private Response queueResponse(AzureRequest request, String method, Map<String, String> query, String path) {
        String[] parts = path.split("/");
        String queueName = parts[0];
        if (parts.length == 1) {
            return queueLevelResponse(request, method, query, queueName);
        }
        if (!"messages".equals(parts[1])) {
            return invalidUri("/" + path);
        }
        return messagesResponse(request, method, query, queueName, parts);
    }

    private Response queueLevelResponse(
            AzureRequest request, String method, Map<String, String> query, String queueName) {
        String comp = query.get("comp");
        boolean read = "GET".equalsIgnoreCase(method) || "HEAD".equalsIgnoreCase(method);
        if (hasUnknownQueueComp(query)) {
            return invalidUri();
        }
        if (isUnsupportedQueueVerb(method, query)) {
            return unsupportedHttpVerb(QUEUE_ALLOWED_VERBS);
        }
        if ("acl".equals(comp)) {
            return handleQueueAcl(request, queueName);
        }
        if ("PUT".equalsIgnoreCase(method) && "metadata".equals(comp)) {
            return setQueueMetadata(request, queueName);
        }
        if (read && "metadata".equals(comp)) {
            return getQueueMetadata(request, queueName);
        }
        if ("PUT".equalsIgnoreCase(method)) {
            return createQueue(request, queueName);
        }
        if ("DELETE".equalsIgnoreCase(method)) {
            return deleteQueue(request, queueName);
        }
        return notImplemented();
    }

    private Response messagesResponse(
            AzureRequest request, String method, Map<String, String> query, String queueName, String[] parts) {
        boolean onOneMessage = parts.length > 2;
        boolean unsupported = isUnsupportedMessagesVerb(method, onOneMessage);
        if (unsupported && onOneMessage) {
            return unsupportedHttpVerb(MESSAGE_ALLOWED_VERBS);
        }
        if (unsupported) {
            return unsupportedHttpVerb();
        }
        if ("POST".equalsIgnoreCase(method)) {
            return putMessage(request, queueName);
        }
        if ("GET".equalsIgnoreCase(method)) {
            return getMessages(request, queueName, "true".equals(query.get("peekonly")));
        }
        if ("PUT".equalsIgnoreCase(method) && onOneMessage) {
            return updateMessage(request, queueName, parts[2], query.get("popreceipt"));
        }
        if ("DELETE".equalsIgnoreCase(method) && onOneMessage) {
            return deleteMessage(request, queueName, parts[2], query.get("popreceipt"));
        }
        if ("DELETE".equalsIgnoreCase(method)) {
            return clearMessages(request, queueName);
        }
        return notImplemented();
    }

    private static Response notImplemented() {
        return new AzureErrorResponse("NotImplemented", "The requested operation is not implemented.")
                .toXmlResponse(501);
    }

    private Response getQueueServiceProperties() {
        String xml = new XmlBuilder()
            .start("StorageServiceProperties")
                .start("Logging")
                    .elem("Version", "1.0")
                    .elem("Delete", "false")
                    .elem("Read", "false")
                    .elem("Write", "false")
                    .start("RetentionPolicy").elem("Enabled", "false").end("RetentionPolicy")
                .end("Logging")
                .start("HourMetrics")
                    .elem("Version", "1.0")
                    .elem("Enabled", "false")
                    .start("RetentionPolicy").elem("Enabled", "false").end("RetentionPolicy")
                .end("HourMetrics")
                .start("MinuteMetrics")
                    .elem("Version", "1.0")
                    .elem("Enabled", "false")
                    .start("RetentionPolicy").elem("Enabled", "false").end("RetentionPolicy")
                .end("MinuteMetrics")
                .selfClose("Cors")
            .end("StorageServiceProperties")
            .build();
        return Response.ok(xml, "application/xml").build();
    }

    private Response createQueue(AzureRequest request, String queueName) {
        String key = nsKey(request.accountName(), queueName);
        synchronized (queueRecordLock) {
            if (!accountGate.admits(request.storageAdmission())) {
                return accountNotFound();
            }
            if (store.get(key).isPresent()) {
                return Response.status(Response.Status.NO_CONTENT).build();
            }
            store.put(key,
                    new StoredObject("", new byte[0], readMetadataHeaders(request), Instant.now(), ""));
        }
        return Response.status(Response.Status.CREATED).build();
    }

    private Response deleteQueue(AzureRequest request, String queueName) {
        removeQueue(request.accountName(), queueName);
        return Response.status(Response.Status.NO_CONTENT).build();
    }

    /** Whether {@code queueName} exists in {@code accountName}, for the ARM queue resource. */
    public boolean queueExists(String accountName, String queueName) {
        return store.get(nsKey(accountName, queueName)).isPresent();
    }

    /**
     * Deletes a queue and its messages, as Delete Queue does, for the ARM queue resource.
     *
     * @return {@code false} when there was no such queue
     */
    public boolean deleteQueue(String accountName, String queueName) {
        // The check and the delete are one step under the queue record lock (re-entrant), so of two overlapping
        // deletes only one finds the queue and answers that it removed it.
        synchronized (queueRecordLock) {
            if (!queueExists(accountName, queueName)) {
                return false;
            }
            removeQueue(accountName, queueName);
            return true;
        }
    }

    /** Deletes every queue of an account and their messages, for an ARM delete of the storage account. */
    public void deleteQueues(String accountName) {
        String accountPrefix = NS_PREFIX + accountName + "/";
        synchronized (queueRecordLock) {
            store.keys().stream()
                    .filter(k -> k.startsWith(accountPrefix))
                    .map(k -> k.substring(accountPrefix.length()))
                    .toList()
                    .forEach(queueName -> removeQueue(accountName, queueName));
        }
    }

    private void removeQueue(String accountName, String queueName) {
        // Messages go before the record, so a sweep that throws leaves the record for a retry to find. Both steps
        // hold the message lock, under which Put Message rechecks the record, so no send lands between them.
        synchronized (queueRecordLock) {
            synchronized (messageLock(accountName, queueName)) {
                removeMessages(accountName, queueName);
                store.delete(nsKey(accountName, queueName));
            }
        }
    }

    private void removeMessages(String accountName, String queueName) {
        String keyPrefix = objKey(accountName, queueName, "");
        synchronized (messageLock(accountName, queueName)) {
            store.keys().stream()
                    .filter(k -> k.startsWith(keyPrefix))
                    .toList()
                    .forEach(store::delete);
        }
    }

    private Response listQueues(AzureRequest request) {
        String prefix = request.queryParams().getOrDefault("prefix", "");
        String nsFilter = NS_PREFIX + request.accountName() + "/" + prefix;
        boolean includeMetadata = includes(request.queryParams().get("include"), "metadata");

        List<QueueModels.QueueItem> queues = store.keys().stream()
                .filter(k -> k.startsWith(nsFilter))
                .map(k -> {
                    String name = k.substring(NS_PREFIX.length() + request.accountName().length() + 1);
                    Map<String, String> metadata = includeMetadata
                            ? store.get(k).map(StoredObject::metadata).orElseGet(Collections::emptyMap)
                            : Collections.emptyMap();
                    return new QueueModels.QueueItem(name, metadata);
                })
                .collect(Collectors.toList());

        QueueModels.QueueListResponse response = new QueueModels.QueueListResponse(
                "http://localhost:4577/" + request.accountName(),
                prefix, "", 1000, queues, ""
        );

        return Response.ok(XmlUtils.toXml(response)).type(MediaType.APPLICATION_XML).build();
    }

    private Response getQueueMetadata(AzureRequest request, String queueName) {
        Optional<StoredObject> queue = store.get(nsKey(request.accountName(), queueName));
        if (queue.isEmpty()) {
            return new AzureErrorResponse("QueueNotFound", "The specified queue does not exist.")
                    .toXmlResponse(Response.Status.NOT_FOUND.getStatusCode());
        }

        Response.ResponseBuilder rb = Response.ok()
                .header("x-ms-approximate-messages-count", approximateMessageCount(request, queueName));
        queue.get().metadata().forEach((name, value) -> rb.header("x-ms-meta-" + name, value));
        return rb.build();
    }

    private Response setQueueMetadata(AzureRequest request, String queueName) {
        String key = nsKey(request.accountName(), queueName);
        synchronized (queueRecordLock) {
            if (!accountGate.admits(request.storageAdmission())) {
                return accountNotFound();
            }
            Optional<StoredObject> queue = store.get(key);
            if (queue.isEmpty()) {
                return queueNotFound();
            }
            store.put(key, new StoredObject("", queue.get().data(), readMetadataHeaders(request), Instant.now(), ""));
        }
        return Response.status(Response.Status.NO_CONTENT).build();
    }

    private Response handleQueueAcl(AzureRequest request, String queueName) {
        String method = request.method();
        if ("GET".equalsIgnoreCase(method) || "HEAD".equalsIgnoreCase(method)) {
            return getQueueAcl(request, queueName);
        }
        if ("PUT".equalsIgnoreCase(method)) {
            return setQueueAcl(request, queueName);
        }
        return notImplemented();
    }

    private Response getQueueAcl(AzureRequest request, String queueName) {
        Optional<StoredObject> queue = store.get(nsKey(request.accountName(), queueName));
        if (queue.isEmpty()) {
            return queueNotFound();
        }
        byte[] stored = queue.get().data();
        String xml = stored.length == 0
                ? SignedIdentifiers.emptyXml()
                : new String(stored, StandardCharsets.UTF_8);
        return Response.ok(xml, MediaType.APPLICATION_XML).build();
    }

    private Response setQueueAcl(AzureRequest request, String queueName) {
        List<SignedIdentifiers.SignedIdentifier> identifiers;
        try {
            identifiers = SignedIdentifiers.parse(new String(
                    StorageControlBody.read(request, StorageControlBody.ACL_LIMIT), StandardCharsets.UTF_8));
        } catch (StorageControlBody.TooLargeException e) {
            return e.toResponse();
        } catch (IOException | XMLStreamException | JacksonException e) {
            LOGGER.debugv("Rejecting queue ACL body for {0}: {1}", queueName, e.getMessage());
            return invalidXmlDocument();
        }
        if (!SignedIdentifiers.isValid(identifiers, QUEUE_SAS_PERMISSIONS)) {
            return invalidXmlDocument();
        }
        String key = nsKey(request.accountName(), queueName);
        synchronized (queueRecordLock) {
            if (!accountGate.admits(request.storageAdmission())) {
                return accountNotFound();
            }
            Optional<StoredObject> queue = store.get(key);
            if (queue.isEmpty()) {
                return queueNotFound();
            }
            byte[] acl = identifiers.isEmpty()
                    ? new byte[0]
                    : SignedIdentifiers.toXml(identifiers).getBytes(StandardCharsets.UTF_8);
            store.put(key, new StoredObject("", acl, queue.get().metadata(), Instant.now(), ""));
        }
        return Response.status(Response.Status.NO_CONTENT).build();
    }

    /** The queue's stored access policies, empty when the queue is missing or its ACL does not parse. */
    private Optional<List<SignedIdentifiers.SignedIdentifier>> storedPolicies(AzureRequest request, String queueName) {
        Optional<StoredObject> queue = store.get(nsKey(request.accountName(), queueName));
        if (queue.isEmpty()) {
            return Optional.empty();
        }
        byte[] stored = queue.get().data();
        if (stored.length == 0) {
            return Optional.of(List.of());
        }
        try {
            return Optional.of(SignedIdentifiers.parse(new String(stored, StandardCharsets.UTF_8)));
        } catch (XMLStreamException | JacksonException e) {
            LOGGER.debugv("Stored ACL of queue {0} does not parse: {1}", queueName, e.getMessage());
            return Optional.empty();
        }
    }

    private static Response accountNotFound() {
        return StorageAccountGate.refusal().toXmlResponse(Response.Status.NOT_FOUND.getStatusCode());
    }

    private static Response invalidXmlDocument() {
        return SignedIdentifiers.invalidXmlDocument().toXmlResponse(Response.Status.BAD_REQUEST.getStatusCode());
    }

    /** A body that could not be read says nothing about its XML, so it is a 500 that a client may retry. */
    private static Response unreadableBody(String queueName, IOException e) {
        LOGGER.debugv("Could not read a message body for {0}: {1}", queueName, e.getMessage());
        return Response.serverError().build();
    }

    private static Response queueNotFound() {
        return new AzureErrorResponse("QueueNotFound", "The specified queue does not exist.")
                .toXmlResponse(Response.Status.NOT_FOUND.getStatusCode());
    }

    private Response putMessage(AzureRequest request, String queueName) {
        if (store.get(nsKey(request.accountName(), queueName)).isEmpty()) {
            return new AzureErrorResponse("QueueNotFound", "The specified queue does not exist.")
                    .toXmlResponse(Response.Status.NOT_FOUND.getStatusCode());
        }
        String text;
        try {
            text = parseMessageText(StorageControlBody.read(request, StorageControlBody.MESSAGE_LIMIT));
        } catch (StorageControlBody.TooLargeException e) {
            return e.toResponse();
        } catch (XMLStreamException e) {
            LOGGER.debugv("Rejecting Put Message body for {0}: {1}", queueName, e.getMessage());
            return invalidXmlDocument();
        } catch (IOException e) {
            return unreadableBody(queueName, e);
        }

        Instant now = Instant.now();
        long visibilityTimeoutSecs;
        Long ttlSecs;
        try {
            visibilityTimeoutSecs = parseLongQuery(request, "visibilitytimeout", 0);
            ttlSecs = parseMessageTtl(request);
        } catch (NumberFormatException e) {
            return new AzureErrorResponse("InvalidQueryParameterValue",
                    "visibilitytimeout and messagettl must be valid integers.")
                    .toXmlResponse(Response.Status.BAD_REQUEST.getStatusCode());
        }
        if (visibilityTimeoutSecs < 0 || visibilityTimeoutSecs > MAX_VISIBILITY_TIMEOUT_SECONDS) {
            return new AzureErrorResponse("OutOfRangeQueryParameterValue",
                    "The visibilitytimeout parameter must be between 0 and 604800.")
                    .toXmlResponse(Response.Status.BAD_REQUEST.getStatusCode());
        }

        if (ttlSecs != null && ttlSecs <= visibilityTimeoutSecs) {
            return new AzureErrorResponse("OutOfRangeQueryParameterValue",
                    "The messagettl parameter must be greater than visibilitytimeout.")
                    .toXmlResponse(Response.Status.BAD_REQUEST.getStatusCode());
        }

        String messageId = UUID.randomUUID().toString();
        String insertionTime = RFC1123_DATE_TIME.format(now);
        Instant expirationInstant = ttlSecs == null ? null : now.plusSeconds(ttlSecs);
        String expirationTime = expirationInstant == null ? NEVER_EXPIRES : RFC1123_DATE_TIME.format(expirationInstant);
        String popReceipt = UUID.randomUUID().toString();
        Instant visibleAt = now.plusSeconds(visibilityTimeoutSecs);

        Map<String, String> metadata = new HashMap<>();
        metadata.put("InsertionTime", insertionTime);
        metadata.put("_insertionEpoch", String.valueOf(now.getEpochSecond()));
        if (expirationInstant != null) {
            metadata.put("_expirationEpoch", String.valueOf(expirationInstant.getEpochSecond()));
        }
        metadata.put("MessageText", text);
        metadata.put("PopReceipt", popReceipt);
        metadata.put("DequeueCount", "0");
        metadata.put("_visibleAt", String.valueOf(visibleAt.toEpochMilli()));

        // Keys sort in send order; the counter orders messages sent in the same millisecond.
        String key = String.format("%013d-%012d-%s", System.currentTimeMillis(), SEND_SEQUENCE.incrementAndGet(), messageId);
        // A queue deleted while the body was read has had its messages swept already; removeQueue sweeps them
        // and drops the record under this lock, so a recheck here cannot write a message the sweep missed.
        synchronized (messageLock(request.accountName(), queueName)) {
            if (!accountGate.admits(request.storageAdmission())) {
                return accountNotFound();
            }
            if (store.get(nsKey(request.accountName(), queueName)).isEmpty()) {
                return queueNotFound();
            }
            store.put(objKey(request.accountName(), queueName, key),
                    new StoredObject(key, text.getBytes(), metadata, Instant.now(), messageId));
        }

        QueueModels.QueueMessageItem item = new QueueModels.QueueMessageItem(
                messageId, insertionTime, expirationTime, popReceipt,
                RFC1123_DATE_TIME.format(visibleAt), 0, text
        );

        return Response.status(Response.Status.CREATED)
                .type(MediaType.APPLICATION_XML)
                .entity(XmlUtils.toXml(new QueueModels.QueueMessageResponse(List.of(item))))
                .build();
    }

    private Response getMessages(AzureRequest request, String queueName, boolean peekOnly) {
        if (store.get(nsKey(request.accountName(), queueName)).isEmpty()) {
            return new AzureErrorResponse("QueueNotFound", "The specified queue does not exist.")
                    .toXmlResponse(Response.Status.NOT_FOUND.getStatusCode());
        }
        int numOfMessages;
        try {
            numOfMessages = Integer.parseInt(request.queryParams().getOrDefault("numofmessages", "1"));
            if (numOfMessages < 1 || numOfMessages > 32) {
                return new AzureErrorResponse("OutOfRangeQueryParameterValue",
                        "The numofmessages parameter must be between 1 and 32.")
                        .toXmlResponse(Response.Status.BAD_REQUEST.getStatusCode());
            }
        } catch (NumberFormatException e) {
            return new AzureErrorResponse("InvalidQueryParameterValue",
                    "numofmessages must be a valid integer.")
                    .toXmlResponse(Response.Status.BAD_REQUEST.getStatusCode());
        }

        long visibilityTimeoutSecs;
        try {
            visibilityTimeoutSecs = Long.parseLong(request.queryParams().getOrDefault("visibilitytimeout", String.valueOf(DEFAULT_VISIBILITY_TIMEOUT_SECONDS)));
            if (visibilityTimeoutSecs < 1 || visibilityTimeoutSecs > MAX_VISIBILITY_TIMEOUT_SECONDS) {
                return new AzureErrorResponse("OutOfRangeQueryParameterValue",
                        "The visibilitytimeout parameter must be between 1 and 604800.")
                        .toXmlResponse(Response.Status.BAD_REQUEST.getStatusCode());
            }
        } catch (NumberFormatException e) {
            visibilityTimeoutSecs = 30;
        }

        if (peekOnly) {
            return messageList(peekMessages(request.accountName(), queueName, numOfMessages));
        }
        return receiveMessages(request, queueName, numOfMessages, visibilityTimeoutSecs)
                .map(QueueServiceHandler::messageList)
                .orElseGet(QueueServiceHandler::accountNotFound);
    }

    private static Response messageList(List<QueueModels.QueueMessageItem> messages) {
        return Response.ok(XmlUtils.toXml(new QueueModels.QueueMessageResponse(messages))).type(MediaType.APPLICATION_XML).build();
    }

    /** Peek Messages changes nothing, so it needs no lock, and its items carry no pop receipt or next-visible time. */
    private List<QueueModels.QueueMessageItem> peekMessages(String accountName, String queueName, int numOfMessages) {
        return visibleMessages(accountName, queueName, Instant.now(), numOfMessages).stream()
                .map(so -> messageItem(so, null, null))
                .collect(Collectors.toList());
    }

    /**
     * Picks the visible messages and hides them in one step under the queue's message lock. Azure hides a
     * retrieved message from "other clients" for the visibility timeout, so two concurrent receives return
     * disjoint messages. Hiding them is a write, so it asks the account gate as every write does.
     *
     * @return empty when the account was deleted since the request arrived, so nothing was received
     */
    private Optional<List<QueueModels.QueueMessageItem>> receiveMessages(
            AzureRequest request, String queueName, int numOfMessages, long visibilityTimeoutSecs) {
        String accountName = request.accountName();
        List<QueueModels.QueueMessageItem> received = new ArrayList<>();
        synchronized (messageLock(accountName, queueName)) {
            if (!accountGate.admits(request.storageAdmission())) {
                return Optional.empty();
            }
            Instant now = Instant.now();
            Instant hiddenUntil = now.plusSeconds(visibilityTimeoutSecs);
            for (StoredObject so : visibleMessages(accountName, queueName, now, numOfMessages)) {
                Map<String, String> meta = new HashMap<>(so.metadata());
                meta.put("_visibleAt", String.valueOf(hiddenUntil.toEpochMilli()));
                int dequeueCount = Integer.parseInt(meta.getOrDefault("DequeueCount", "0")) + 1;
                meta.put("DequeueCount", String.valueOf(dequeueCount));
                meta.put("PopReceipt", UUID.randomUUID().toString());
                StoredObject hidden = new StoredObject(so.key(), so.data(), meta, so.lastModified(), so.etag());
                store.put(objKey(accountName, queueName, so.key()), hidden);
                received.add(messageItem(hidden, meta.get("PopReceipt"), RFC1123_DATE_TIME.format(hiddenUntil)));
            }
        }
        return Optional.of(received);
    }

    private List<StoredObject> visibleMessages(String accountName, String queueName, Instant now, int numOfMessages) {
        String keyPrefix = objKey(accountName, queueName, "");
        return store.scan(k -> k.startsWith(keyPrefix)).stream()
                .filter(so -> isVisible(so, now))
                .sorted(Comparator.comparing(StoredObject::key))
                .limit(numOfMessages)
                .collect(Collectors.toList());
    }

    private static QueueModels.QueueMessageItem messageItem(StoredObject so, String popReceipt, String timeNextVisible) {
        Map<String, String> meta = so.metadata();
        return new QueueModels.QueueMessageItem(
                so.etag(),
                meta.get("InsertionTime"),
                expirationTime(meta),
                popReceipt,
                timeNextVisible,
                Integer.parseInt(meta.getOrDefault("DequeueCount", "0")),
                new String(so.data())
        );
    }

    private boolean isVisible(StoredObject so, Instant now) {
        if (isExpired(so, now)) {
            return false;
        }
        String visibleAt = so.metadata().get("_visibleAt");
        if (visibleAt == null) return true;
        try {
            long stored = Long.parseLong(visibleAt);
            Instant deadline = stored < LEGACY_EPOCH_SECONDS_CEILING
                    ? Instant.ofEpochSecond(stored)
                    : Instant.ofEpochMilli(stored);
            return deadline.isBefore(now);
        } catch (NumberFormatException e) {
            return true;
        }
    }

    private Response deleteMessage(AzureRequest request, String queueName, String messageId, String popReceipt) {
        if (store.get(nsKey(request.accountName(), queueName)).isEmpty()) {
            return new AzureErrorResponse("QueueNotFound", "The specified queue does not exist.")
                    .toXmlResponse(Response.Status.NOT_FOUND.getStatusCode());
        }
        if (popReceipt == null || popReceipt.isBlank()) {
            return new AzureErrorResponse("InvalidQueryParameterValue",
                    "The popreceipt query parameter is required.")
                    .toXmlResponse(Response.Status.BAD_REQUEST.getStatusCode());
        }
        String keyPrefix = objKey(request.accountName(), queueName, "");
        synchronized (messageLock(request.accountName(), queueName)) {
            Optional<StoredObject> message = store.scan(k -> k.startsWith(keyPrefix)).stream()
                    .filter(so -> messageId.equals(so.etag()))
                    .findFirst();
            if (message.isEmpty() || isExpired(message.get(), Instant.now())) {
                return new AzureErrorResponse("MessageNotFound", "The specified message does not exist.")
                        .toXmlResponse(Response.Status.NOT_FOUND.getStatusCode());
            }
            if (!popReceipt.equals(message.get().metadata().get("PopReceipt"))) {
                return new AzureErrorResponse("PopReceiptMismatch", "The specified pop receipt did not match.")
                        .toXmlResponse(Response.Status.BAD_REQUEST.getStatusCode());
            }
            store.delete(objKey(request.accountName(), queueName, message.get().key()));
        }
        return Response.status(Response.Status.NO_CONTENT).build();
    }

    private Response updateMessage(AzureRequest request, String queueName, String messageId, String popReceipt) {
        if (store.get(nsKey(request.accountName(), queueName)).isEmpty()) {
            return new AzureErrorResponse("QueueNotFound", "The specified queue does not exist.")
                    .toXmlResponse(Response.Status.NOT_FOUND.getStatusCode());
        }
        if (popReceipt == null || popReceipt.isBlank()) {
            return new AzureErrorResponse("InvalidQueryParameterValue",
                    "The popreceipt query parameter is required.")
                    .toXmlResponse(Response.Status.BAD_REQUEST.getStatusCode());
        }

        long visibilityTimeoutSecs;
        try {
            visibilityTimeoutSecs = Long.parseLong(request.queryParams().getOrDefault("visibilitytimeout", String.valueOf(DEFAULT_VISIBILITY_TIMEOUT_SECONDS)));
            if (visibilityTimeoutSecs < 0 || visibilityTimeoutSecs > MAX_VISIBILITY_TIMEOUT_SECONDS) {
                return new AzureErrorResponse("OutOfRangeQueryParameterValue",
                        "The visibilitytimeout parameter must be between 0 and 604800.")
                        .toXmlResponse(Response.Status.BAD_REQUEST.getStatusCode());
            }
        } catch (NumberFormatException e) {
            return new AzureErrorResponse("InvalidQueryParameterValue",
                    "visibilitytimeout must be a valid integer.")
                    .toXmlResponse(Response.Status.BAD_REQUEST.getStatusCode());
        }

        // Read before the message lock is taken, so a slow upload does not hold up the queue's other receives.
        Optional<String> newText;
        try {
            newText = readMessageText(request);
        } catch (StorageControlBody.TooLargeException e) {
            return e.toResponse();
        } catch (XMLStreamException e) {
            LOGGER.debugv("Rejecting Update Message body for {0}: {1}", queueName, e.getMessage());
            return invalidXmlDocument();
        } catch (IOException e) {
            return unreadableBody(queueName, e);
        }

        String keyPrefix = objKey(request.accountName(), queueName, "");
        synchronized (messageLock(request.accountName(), queueName)) {
            if (!accountGate.admits(request.storageAdmission())) {
                return accountNotFound();
            }
            Optional<StoredObject> existing = store.scan(k -> k.startsWith(keyPrefix)).stream()
                    .filter(so -> messageId.equals(so.etag()))
                    .findFirst();
            if (existing.isEmpty() || isExpired(existing.get(), Instant.now())) {
                return new AzureErrorResponse("MessageNotFound", "The specified message does not exist.")
                        .toXmlResponse(Response.Status.NOT_FOUND.getStatusCode());
            }
            if (!popReceipt.equals(existing.get().metadata().get("PopReceipt"))) {
                return new AzureErrorResponse("PopReceiptMismatch", "The specified pop receipt did not match.")
                        .toXmlResponse(Response.Status.BAD_REQUEST.getStatusCode());
            }

            String messageText = newText.orElse(existing.get().metadata().get("MessageText"));
            Instant visibleAt = Instant.now().plusSeconds(visibilityTimeoutSecs);
            String newPopReceipt = UUID.randomUUID().toString();
            Map<String, String> meta = new HashMap<>(existing.get().metadata());
            meta.put("MessageText", messageText);
            meta.put("PopReceipt", newPopReceipt);
            meta.put("_visibleAt", String.valueOf(visibleAt.toEpochMilli()));

            store.put(objKey(request.accountName(), queueName, existing.get().key()),
                    new StoredObject(existing.get().key(), messageText.getBytes(), meta,
                            Instant.now(), existing.get().etag()));

            return Response.status(Response.Status.NO_CONTENT)
                    .header("x-ms-popreceipt", newPopReceipt)
                    .header("x-ms-time-next-visible", RFC1123_DATE_TIME.format(visibleAt))
                    .build();
        }
    }

    /**
     * The message text of an Update Message request, or empty when it has no body: an update without one keeps the
     * message text and only moves the visibility timeout, which is how SDK clients extend a lease
     * (updateMessage(id, popReceipt, undefined, timeout)). A body that is there follows the rules of Put Message.
     */
    private Optional<String> readMessageText(AzureRequest request) throws IOException, XMLStreamException {
        byte[] body = StorageControlBody.read(request, StorageControlBody.MESSAGE_LIMIT);
        if (body.length == 0) {
            return Optional.empty();
        }
        return Optional.of(parseMessageText(body));
    }

    /**
     * The text of the first {@code MessageText} of a {@code QueueMessage} document. Both names must match in case and
     * have no namespace, and whatever else the root holds is ignored. The parser gets the bytes, so it honours a
     * declared encoding and refuses invalid ones.
     *
     * @throws XMLStreamException when the body is not a well-formed {@code QueueMessage} document with a text
     */
    private String parseMessageText(byte[] body) throws XMLStreamException {
        // Not a stream reader: Woodstox parses its text lazily and reports a malformed one from getText() unchecked.
        XMLEventReader reader = xmlMapper.tokenStreamFactory().getXMLInputFactory()
                .createXMLEventReader(new ByteArrayInputStream(body));
        try {
            if (!QUEUE_MESSAGE.equals(reader.nextTag().asStartElement().getName())) {
                throw new XMLStreamException("The root element is not QueueMessage");
            }
            String text = firstMessageText(reader);
            // Reads to the end of the document, so that content after the root is refused.
            while (reader.hasNext()) {
                reader.nextEvent();
            }
            if (text == null) {
                throw new XMLStreamException("The document has no MessageText");
            }
            return text;
        } finally {
            reader.close();
        }
    }

    /** Reads up to the end of the root element; null when none of its children is a {@code MessageText}. */
    private static String firstMessageText(XMLEventReader reader) throws XMLStreamException {
        String text = null;
        XMLEvent event = reader.nextEvent();
        while (!event.isEndElement()) {
            if (event.isStartElement()) {
                text = messageTextOr(text, event.asStartElement(), reader);
            }
            event = reader.nextEvent();
        }
        return text;
    }

    /** Reads {@code child} to its end; its text when it is the first {@code MessageText}, else {@code found}. */
    private static String messageTextOr(String found, StartElement child, XMLEventReader reader)
            throws XMLStreamException {
        String content = joinedText(reader);
        if (found == null && MESSAGE_TEXT.equals(child.getName())) {
            return content;
        }
        return found;
    }

    /** Reads the open element to its end, joining its text with that of any markup inside it. */
    private static String joinedText(XMLEventReader reader) throws XMLStreamException {
        StringBuilder text = new StringBuilder();
        int depth = 1;
        while (depth > 0) {
            XMLEvent event = reader.nextEvent();
            if (event.isCharacters()) {
                text.append(event.asCharacters().getData());
            }
            if (event.isStartElement()) {
                depth++;
            }
            if (event.isEndElement()) {
                depth--;
            }
        }
        return text.toString();
    }

    private Response clearMessages(AzureRequest request, String queueName) {
        removeMessages(request.accountName(), queueName);
        return Response.status(Response.Status.NO_CONTENT).build();
    }

    /**
     * Counts hidden messages too, as Azure does: its count is "not lower than the actual number of
     * messages in the queue", whereas Peek Messages returns visible messages only. A client that
     * must tell an empty queue from one whose message is hidden relies on the difference.
     */
    private long approximateMessageCount(AzureRequest request, String queueName) {
        String keyPrefix = objKey(request.accountName(), queueName, "");
        Instant now = Instant.now();
        return store.scan(k -> k.startsWith(keyPrefix)).stream()
                .filter(so -> !isExpired(so, now))
                .count();
    }

    private static Map<String, String> readMetadataHeaders(AzureRequest request) {
        Map<String, String> metadata = new HashMap<>();
        request.headers().getRequestHeaders().forEach((name, values) -> {
            String lower = name.toLowerCase(Locale.ROOT);
            if (lower.startsWith("x-ms-meta-") && !values.isEmpty()) {
                metadata.put(name.substring("x-ms-meta-".length()), values.get(0));
            }
        });
        return metadata;
    }

    private static boolean includes(String include, String value) {
        if (include == null || include.isBlank()) {
            return false;
        }
        return Arrays.stream(include.split(","))
                .map(String::trim)
                .anyMatch(item -> item.equalsIgnoreCase(value));
    }

    private static long parseLongQuery(AzureRequest request, String name, long defaultValue) {
        String value = request.queryParams().get(name);
        if (value == null || value.isBlank()) {
            return defaultValue;
        }
        return Long.parseLong(value);
    }

    private static Long parseMessageTtl(AzureRequest request) {
        String value = request.queryParams().get("messagettl");
        if (value == null || value.isBlank()) {
            return DEFAULT_MESSAGE_TTL_SECONDS;
        }
        long ttl = Long.parseLong(value);
        if (ttl == -1) {
            return null;
        }
        if (ttl < 1) {
            throw new NumberFormatException("messagettl must be positive or -1");
        }
        return ttl;
    }

    private static boolean isExpired(StoredObject so, Instant now) {
        String expirationEpoch = so.metadata().get("_expirationEpoch");
        if (expirationEpoch == null) {
            return false;
        }
        try {
            return !Instant.ofEpochSecond(Long.parseLong(expirationEpoch)).isAfter(now);
        } catch (NumberFormatException e) {
            return false;
        }
    }

    private static String expirationTime(Map<String, String> metadata) {
        String expirationEpoch = metadata.get("_expirationEpoch");
        if (expirationEpoch == null) {
            return NEVER_EXPIRES;
        }
        try {
            return RFC1123_DATE_TIME.format(Instant.ofEpochSecond(Long.parseLong(expirationEpoch)));
        } catch (NumberFormatException e) {
            return NEVER_EXPIRES;
        }
    }

    public void clear() {
        store.clear();
    }

    /**
     * Creates the queue if it does not exist; an existing queue keeps its metadata and access policies.
     *
     * @return {@code false} when the account was deleted since {@code admission}, so nothing was written
     */
    public boolean ensureQueue(StorageAccountGate.Admission admission, String queueName) {
        String key = nsKey(admission.account(), queueName);
        synchronized (queueRecordLock) {
            if (!accountGate.admits(admission)) {
                return false;
            }
            if (store.get(key).isEmpty()) {
                store.put(key, NS_SENTINEL);
            }
            return true;
        }
    }

    private static String nsKey(String accountName, String queueName) {
        return NS_PREFIX + accountName + "/" + queueName;
    }

    private static String objKey(String accountName, String queueName, String key) {
        return accountName + "/" + queueName + "/" + key;
    }

    private Object messageLock(String accountName, String queueName) {
        return messageLocks[Math.floorMod(objKey(accountName, queueName, "").hashCode(), messageLocks.length)];
    }
}
