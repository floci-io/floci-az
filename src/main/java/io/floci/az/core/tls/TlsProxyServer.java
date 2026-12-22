package io.floci.az.core.tls;

import io.floci.az.config.EmulatorConfig;
import io.floci.az.core.BannerLogger;
import io.floci.az.core.TrustedImdsPeerRegistry;
import io.quarkus.runtime.Startup;
import io.vertx.core.Future;
import io.vertx.core.Handler;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.net.NetClient;
import io.vertx.core.net.NetServer;
import io.vertx.core.net.NetServerOptions;
import io.vertx.core.net.NetSocket;
import io.vertx.core.streams.WriteStream;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

/**
 * A TCP proxy server that enables HTTP and HTTPS on the same port.
 *
 * <p>When TLS is enabled, Quarkus serves HTTP on an internal port ({@value HTTP_BACKEND_PORT})
 * and HTTPS on another internal port ({@value HTTPS_BACKEND_PORT}). This proxy listens on the
 * public floci-az port and inspects the first byte of each incoming connection:
 * <ul>
 *   <li>{@code 0x16} (TLS ClientHello) → proxy to HTTPS backend (port {@value HTTPS_BACKEND_PORT})</li>
 *   <li>Anything else → proxy to HTTP backend (port {@value HTTP_BACKEND_PORT})</li>
 * </ul>
 *
 * <p>The same protocol-detecting handler is also bound on the configurable
 * {@code floci-az.tls.https-port} (443 by default). Azure SDKs default to {@code https://}
 * endpoints on the conventional 443 unless an explicit port is configured; binding 443 lets
 * those clients reach floci-az. The extra binding is skipped when the port is {@code 0} or
 * equals the public port.
 *
 * <p>On a TLS connection the proxy also reads the opening handshake records as they pass
 * ({@link TlsHandshakeObserver}) and logs a {@code WARN} when a client rejects floci-az's
 * certificate, once per client address per minute. Quarkus, which terminates TLS, reports such a
 * failure nowhere, and the client's own error ({@code x509: certificate signed by unknown
 * authority}) does not say where the CA is.
 *
 * <p>This bean is only active when {@code floci-az.tls.enabled=true}. When TLS is disabled,
 * Quarkus serves HTTP directly on the public port and this proxy is not started.
 */
@ApplicationScoped
@Startup
public class TlsProxyServer {

    private static final Logger LOG = Logger.getLogger(TlsProxyServer.class);

    /** TLS record content type for Handshake (ClientHello). */
    private static final byte TLS_HANDSHAKE = 0x16;

    private static final int HTTP_BACKEND_PORT = TlsConfigSource.HTTP_INTERNAL_PORT;
    private static final int HTTPS_BACKEND_PORT = TlsConfigSource.HTTPS_INTERNAL_PORT;

    private final Vertx vertx;
    private final EmulatorConfig config;
    private final TrustedImdsPeerRegistry trustedImdsPeers;
    private final int httpBackendPort;
    private final int httpsBackendPort;
    private final List<NetServer> proxyServers = new ArrayList<>();
    private final BiConsumer<String, TlsHandshakeObserver.Rejection> rejections;
    private final Map<String, Instant> lastWarned = new ConcurrentHashMap<>();
    private NetClient client;

    /** A client address is warned about at most this often, so a retrying client does not flood the log. */
    static final Duration WARN_INTERVAL = Duration.ofMinutes(1);

    /** Past this many remembered addresses the expired ones are dropped, or all of them if none has expired. */
    private static final int MAX_REMEMBERED_CLIENTS = 1024;

    @Inject
    public TlsProxyServer(Vertx vertx, EmulatorConfig config, TrustedImdsPeerRegistry trustedImdsPeers) {
        this(vertx, config, HTTP_BACKEND_PORT, HTTPS_BACKEND_PORT, null, trustedImdsPeers);
    }

    /** Visible for testing — lets tests point the proxy at backends on non-default ports. */
    TlsProxyServer(Vertx vertx, EmulatorConfig config, int httpBackendPort, int httpsBackendPort) {
        this(vertx, config, httpBackendPort, httpsBackendPort, null, new TrustedImdsPeerRegistry());
    }

    /** Visible for testing: {@code rejections} replaces the rate-limited WARN when not null. */
    TlsProxyServer(Vertx vertx, EmulatorConfig config, int httpBackendPort, int httpsBackendPort,
                   BiConsumer<String, TlsHandshakeObserver.Rejection> rejections) {
        this(vertx, config, httpBackendPort, httpsBackendPort, rejections, new TrustedImdsPeerRegistry());
    }

    TlsProxyServer(Vertx vertx, EmulatorConfig config, int httpBackendPort, int httpsBackendPort,
                   BiConsumer<String, TlsHandshakeObserver.Rejection> rejections,
                   TrustedImdsPeerRegistry trustedImdsPeers) {
        this.vertx = vertx;
        this.config = config;
        this.trustedImdsPeers = trustedImdsPeers;
        this.httpBackendPort = httpBackendPort;
        this.httpsBackendPort = httpsBackendPort;
        this.rejections = rejections != null ? rejections : this::warnRejection;
        startIfTlsEnabled();
    }

    private void startIfTlsEnabled() {
        if (!config.tls().enabled()) {
            return;
        }

        client = vertx.createNetClient();
        Handler<NetSocket> connectHandler = buildConnectHandler();

        for (int port : listenPorts()) {
            NetServerOptions options = new NetServerOptions()
                    .setHost("0.0.0.0")
                    .setPort(port);
            NetServer server = vertx.createNetServer(options);
            server.connectHandler(connectHandler);
            proxyServers.add(server);
            server.listen().onComplete(ar -> {
                if (ar.succeeded()) {
                    LOG.infov("TLS proxy: listening on port {0} (HTTP→{1}, HTTPS→{2})",
                            String.valueOf(port), String.valueOf(httpBackendPort), String.valueOf(httpsBackendPort));
                } else if (port == config.port()) {
                    LOG.errorv("TLS proxy: failed to start on public port {0}: {1}",
                            String.valueOf(port), ar.cause().getMessage());
                } else {
                    // The extra HTTPS port (443 by default) is privileged; binding it fails in
                    // unprivileged environments (e.g. CI/test). Non-fatal — HTTPS on that port is
                    // simply unavailable. Set floci-az.tls.https-port=0 to skip the attempt.
                    LOG.warnv("TLS proxy: could not bind HTTPS port {0} ({1}); HTTPS on {0} unavailable. "
                            + "Binding privileged ports needs elevated privileges — set floci-az.tls.https-port=0 to disable.",
                            String.valueOf(port), ar.cause().getMessage());
                }
            });
        }
    }

    /**
     * The set of ports the proxy listens on: always the public floci-az
     * {@link EmulatorConfig#port()}, plus {@code floci-az.tls.https-port} (443 by default) so
     * Azure-style HTTPS clients reach floci-az. Deduplicated (a coinciding https-port yields a
     * single listener); a non-positive https-port disables the extra binding.
     */
    Set<Integer> listenPorts() {
        Set<Integer> ports = new LinkedHashSet<>();
        ports.add(config.port());
        int httpsPort = config.tls().httpsPort();
        if (httpsPort > 0) {
            ports.add(httpsPort);
        }
        return ports;
    }

    /**
     * Builds the shared connect handler that peeks the first byte to detect TLS and pipes the
     * connection to the matching backend. A single instance is reused across all listen ports.
     */
    private Handler<NetSocket> buildConnectHandler() {
        return frontSocket -> {
            // Pause incoming data until we've peeked at the first byte
            frontSocket.pause();

            frontSocket.handler(buffer -> {
                // Inspect first byte to determine protocol
                boolean tls = buffer.length() > 0 && buffer.getByte(0) == TLS_HANDSHAKE;
                String clientAddress = frontSocket.remoteAddress() != null
                        ? frontSocket.remoteAddress().hostAddress() : "unknown";
                if (tls) {
                    frontSocket.handler(null);
                    frontSocket.pause();
                    forward(frontSocket, buffer, httpsBackendPort, clientAddress, true);
                } else {
                    frontSocket.handler(null);
                    frontSocket.pause();
                    forward(frontSocket, buffer, httpBackendPort, clientAddress, false);
                }
            });

            // Resume to receive the first buffer
            frontSocket.resume();
        };
    }

    /** Captures the transport peer for IMDS before the local TCP proxy replaces it with loopback. */
    private void collectHttpHeaders(NetSocket frontSocket, Buffer initial, String clientAddress) {
        Buffer request = Buffer.buffer().appendBuffer(initial);
        frontSocket.handler(chunk -> {
            request.appendBuffer(chunk);
            processHttpHeaders(frontSocket, request, clientAddress);
        });
        processHttpHeaders(frontSocket, request, clientAddress);
        frontSocket.resume();
    }

    private void processHttpHeaders(NetSocket frontSocket, Buffer request, String clientAddress) {
        byte[] all = request.getBytes();
        int headerEnd = headerEnd(all);
        if (headerEnd < 0) {
            if (all.length > 16 * 1024) frontSocket.close();
            return;
        }
        frontSocket.handler(null);
        frontSocket.pause();
        String header = new String(all, 0, headerEnd, StandardCharsets.ISO_8859_1);
        String[] lines = header.split("\\r\\n", -1);
        boolean imds = lines.length > 0 && lines[0].matches(
                "(?i)\\S+\\s+/metadata/identity/oauth2/token(?:[?]\\S*)?\\s+HTTP/\\d(?:[.]\\d)?");
        Buffer forwarded;
        if (imds) {
            StringBuilder safeHeader = new StringBuilder(lines[0]);
            for (int i = 1; i < lines.length; i++) {
                int colon = lines[i].indexOf(':');
                String name = colon < 0 ? "" : lines[i].substring(0, colon).trim();
                if (!name.equalsIgnoreCase("X-Floci-Imds-Peer") && !name.equalsIgnoreCase("Connection")) {
                    safeHeader.append("\r\n").append(lines[i]);
                }
            }
            safeHeader.append("\r\nX-Floci-Imds-Peer: ").append(clientAddress)
                    .append("\r\nConnection: close");
            forwarded = Buffer.buffer(safeHeader.toString()).appendString("\r\n\r\n");
        } else {
            forwarded = Buffer.buffer().appendBytes(all, 0, headerEnd + 4);
        }
        if (all.length > headerEnd + 4) {
            forwarded.appendBytes(all, headerEnd + 4, all.length - headerEnd - 4);
        }
        forward(frontSocket, forwarded, httpBackendPort, clientAddress, false);
    }

    private static int headerEnd(byte[] bytes) {
        for (int i = 0; i + 3 < bytes.length; i++) {
            if (bytes[i] == '\r' && bytes[i + 1] == '\n' && bytes[i + 2] == '\r' && bytes[i + 3] == '\n') {
                return i;
            }
        }
        return -1;
    }

    private void forward(NetSocket frontSocket, Buffer initial, int backendPort, String clientAddress, boolean tls) {
        TlsHandshakeObserver observer = tls ? new TlsHandshakeObserver() : null;
        client.connect(backendPort, "127.0.0.1").onComplete(ar -> {
            if (ar.failed()) {
                LOG.warnv("TLS proxy: failed to connect to backend port {0}: {1}",
                        String.valueOf(backendPort), ar.cause().getMessage());
                frontSocket.close();
                return;
            }
            NetSocket backSocket = ar.result();
            Runnable releasePeer = trustedImdsPeers.register(backSocket.localAddress(), clientAddress);
            frontSocket.closeHandler(ignored -> {
                releasePeer.run();
                backSocket.close();
            });
            backSocket.closeHandler(ignored -> releasePeer.run());
            WriteStream<Buffer> toBackend = backSocket;
            WriteStream<Buffer> toClient = frontSocket;
            if (observer != null) {
                Consumer<Buffer> fromClient = chunk -> observer.client(chunk.getBytes())
                        .ifPresent(rejection -> rejections.accept(clientAddress, rejection));
                fromClient.accept(initial);
                toBackend = new ObservedWriteStream(backSocket, observer, fromClient);
                toClient = new ObservedWriteStream(frontSocket, observer,
                        chunk -> observer.server(chunk.getBytes()));
            }
            backSocket.write(initial);
            frontSocket.pipeTo(toBackend).onFailure(err ->
                    LOG.debugv("TLS proxy: pipe front→back failed: {0}", err.getMessage()));
            backSocket.pipeTo(toClient).onFailure(err ->
                    LOG.debugv("TLS proxy: pipe back→front failed: {0}", err.getMessage()));
        });
    }

    /**
     * Says where the CA is when a client turns floci-az's certificate down, at most once a minute per
     * client address. The client's own message names neither floci-az nor the fix.
     */
    private void warnRejection(String clientAddress, TlsHandshakeObserver.Rejection rejection) {
        Instant now = Instant.now();
        Instant previous = lastWarned.get(clientAddress);
        if (previous != null && previous.plus(WARN_INTERVAL).isAfter(now)) {
            return;
        }
        if (lastWarned.size() >= MAX_REMEMBERED_CLIENTS) {
            lastWarned.values().removeIf(at -> at.plus(WARN_INTERVAL).isBefore(now));
            if (lastWarned.size() >= MAX_REMEMBERED_CLIENTS) {
                lastWarned.clear();
            }
        }
        lastWarned.put(clientAddress, now);
        LOG.warnv("TLS: a client at {0} rejected floci-az''s certificate during the handshake ({1}). "
                + "It must trust the CA served at {2}/_floci/tls-cert, see {3}",
                clientAddress, rejection.reason(), config.effectiveBaseUrl(), BannerLogger.TLS_TRUST_DOCS);
    }

    /**
     * A pipe target that shows each chunk to the handshake observer before writing it. Once the
     * observer is done, a chunk costs one volatile read.
     */
    private static final class ObservedWriteStream implements WriteStream<Buffer> {

        private final WriteStream<Buffer> delegate;
        private final TlsHandshakeObserver observer;
        private final Consumer<Buffer> inspect;

        ObservedWriteStream(WriteStream<Buffer> delegate, TlsHandshakeObserver observer, Consumer<Buffer> inspect) {
            this.delegate = delegate;
            this.observer = observer;
            this.inspect = inspect;
        }

        private void observe(Buffer chunk) {
            if (!observer.done()) {
                inspect.accept(chunk);
            }
        }

        @Override
        public WriteStream<Buffer> exceptionHandler(Handler<Throwable> handler) {
            delegate.exceptionHandler(handler);
            return this;
        }

        @Override
        public Future<Void> write(Buffer data) {
            observe(data);
            return delegate.write(data);
        }

        @Override
        public Future<Void> end() {
            return delegate.end();
        }

        @Override
        public WriteStream<Buffer> setWriteQueueMaxSize(int maxSize) {
            delegate.setWriteQueueMaxSize(maxSize);
            return this;
        }

        @Override
        public boolean writeQueueFull() {
            return delegate.writeQueueFull();
        }

        @Override
        public WriteStream<Buffer> drainHandler(Handler<Void> handler) {
            delegate.drainHandler(handler);
            return this;
        }
    }

    @PreDestroy
    void stop() {
        for (NetServer server : proxyServers) {
            server.close();
        }
        if (client != null) {
            client.close();
        }
        LOG.info("TLS proxy: stopped");
    }
}
