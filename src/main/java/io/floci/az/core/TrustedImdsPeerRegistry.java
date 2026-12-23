package io.floci.az.core;

import io.vertx.core.net.SocketAddress;
import jakarta.enterprise.context.ApplicationScoped;

import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/** Associates a proxy backend socket with the transport peer accepted on the public listener. */
@ApplicationScoped
public class TrustedImdsPeerRegistry {

    private final ConcurrentHashMap<String, Binding> peers = new ConcurrentHashMap<>();

    public Runnable register(SocketAddress backendLocalAddress, String clientAddress) {
        if (backendLocalAddress != null && clientAddress != null && !clientAddress.isBlank()) {
            String key = key(backendLocalAddress);
            Binding binding = new Binding(clientAddress);
            peers.put(key, binding);
            return () -> peers.remove(key, binding);
        }
        return () -> { };
    }

    public Optional<String> peerFor(SocketAddress backendRemoteAddress) {
        return backendRemoteAddress == null ? Optional.empty()
                : Optional.ofNullable(peers.get(key(backendRemoteAddress))).map(Binding::clientAddress);
    }

    private static String key(SocketAddress address) {
        return address.hostAddress() + ":" + address.port();
    }

    private record Binding(String clientAddress) { }
}
