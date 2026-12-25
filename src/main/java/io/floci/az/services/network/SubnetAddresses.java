package io.floci.az.services.network;

import io.floci.az.core.arm.ArmJson;
import io.floci.az.core.arm.ArmResourceId;
import io.floci.az.core.arm.ArmResourceStore;
import io.floci.az.core.arm.ArmResourceStore.Stored;

import java.net.Inet4Address;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * IPv4 claims are the stored ARM configurations themselves. Resolve and allocate inside
 * ArmResourceStore.createOrUpdate's synchronized callback, before it commits the new document.
 * Deleting a document or moving a configuration releases its old claim without a parallel index.
 */
final class SubnetAddresses {
    static final class Invalid extends RuntimeException {
        final String code;

        Invalid(String code, String message) {
            super(message);
            this.code = code;
        }
    }

    private record Pool(long start, long end) {
        static Pool parse(String cidr) {
            String[] parts = cidr.split("/", -1);
            if (parts.length != 2 || !parts[1].matches("[0-9]{1,2}")) {
                throw new Invalid("InvalidCIDRNotation", "Invalid subnet prefix " + cidr);
            }
            int bits = Integer.parseInt(parts[1]);
            if (bits > 32) {
                throw new Invalid("InvalidCIDRNotation", "Invalid subnet prefix " + cidr);
            }
            long size = 1L << (32 - bits);
            long base = number(parts[0]) & -size;
            return new Pool(base + 4, base + size - 1);
        }

        boolean contains(long ip) {
            return ip >= start && ip < end;
        }
    }

    private record Request(String name, Map<String, Object> props, String subnet, List<Pool> pools) {}

    private final ArmResourceStore<Map<String, Object>> store;
    private final Map<String, Set<Long>> used = new HashMap<>();
    private final Map<String, Map<String, Long>> previous = new HashMap<>();

    SubnetAddresses(ArmResourceStore<Map<String, Object>> store) {
        this.store = store;
    }

    private static long number(String text) {
        try {
            if (!text.matches("[0-9]{1,3}(\\.[0-9]{1,3}){3}")) {
                throw new IllegalArgumentException();
            }
            return Integer.toUnsignedLong(ByteBuffer.wrap(Inet4Address.ofLiteral(text).getAddress()).getInt());
        } catch (IllegalArgumentException e) {
            throw new Invalid("InvalidIPAddress", "Invalid IPv4 address " + text);
        }
    }

    private static String format(long ip) {
        return (ip >>> 24) + "." + ((ip >>> 16) & 255) + "." + ((ip >>> 8) & 255) + "." + (ip & 255);
    }

    private static String subnet(Map<String, Object> properties) {
        String id = ArmJson.string(ArmJson.cast(properties.get("subnet")), "id", "");
        return ArmResourceId.parse(id).map(ArmResourceId::canonicalKey).orElse("");
    }

    private static String name(Map<String, Object> config) {
        return ArmJson.string(config, "name", "").toLowerCase(Locale.ROOT);
    }

    private static List<?> configs(Map<String, Object> props) {
        return props.get("ipConfigurations") instanceof List<?> values ? values : List.of();
    }

    private List<Pool> resolve(String key) {
        Invalid missing = new Invalid("InvalidResourceReference", "Referenced subnet was not found: " + key);
        Map<String, Object> resource = ArmResourceId.parse(key).flatMap(store::get).map(Stored::value)
                .filter(r -> "Microsoft.Network/virtualNetworks/subnets".equalsIgnoreCase(String.valueOf(r.get("type"))))
                .orElseThrow(() -> missing);
        Map<String, Object> props = ArmJson.cast(resource.get("properties"));
        List<Pool> pools = new ArrayList<>();
        if (props.get("addressPrefix") instanceof String prefix && !prefix.contains(":")) {
            pools.add(Pool.parse(prefix));
        }
        if (props.get("addressPrefixes") instanceof List<?> prefixes) {
            for (Object item : prefixes) {
                if (item instanceof String prefix && !prefix.contains(":")) {
                    pools.add(Pool.parse(prefix));
                }
            }
        }
        if (pools.isEmpty()) {
            throw new Invalid("InvalidSubnet", "Missing IPv4 address range in " + key);
        }
        return pools;
    }

    private void inventory(String owner) {
        for (Stored<Map<String, Object>> entry : store.all()) {
            Map<String, Object> doc = entry.value();
            String type = String.valueOf(doc.get("type"));
            if (!isOwner(type)) {
                continue;
            }
            for (Object item : configs(ArmJson.cast(doc.get("properties")))) {
                Map<String, Object> cfg = ArmJson.cast(item);
                Map<String, Object> props = ArmJson.cast(cfg.get("properties"));
                String key = subnet(props);
                if (!used.containsKey(key) || !(props.get("privateIPAddress") instanceof String ip)
                        || ip.isBlank() || ip.contains(":")) {
                    continue;
                }
                if (owner.equalsIgnoreCase(entry.id().id())) {
                    previous.computeIfAbsent(key, ignored -> new HashMap<>()).put(name(cfg), number(ip));
                } else {
                    used.get(key).add(number(ip));
                }
            }
        }
    }

    static boolean isOwner(String type) {
        return "Microsoft.Network/networkInterfaces".equalsIgnoreCase(type)
                || "Microsoft.Network/azureFirewalls".equalsIgnoreCase(type);
    }

    void assign(String type, String owner, Map<String, Object> props) {
        boolean nic = "Microsoft.Network/networkInterfaces".equalsIgnoreCase(type);
        List<Map<String, Object>> output = new ArrayList<>();
        List<Request> pending = new ArrayList<>();
        for (Object item : configs(props)) {
            Map<String, Object> cfg = new LinkedHashMap<>(ArmJson.cast(item));
            Map<String, Object> ip = new LinkedHashMap<>(ArmJson.cast(cfg.get("properties")));
            cfg.put("properties", ip);
            output.add(cfg);
            // A firewall can have additional public-only IP configurations.
            if (!nic && !ip.containsKey("subnet")) {
                continue;
            }
            String key = subnet(ip);
            if (key.isBlank()) {
                throw new Invalid("InvalidResourceReference", "A subnet id is required for " + owner);
            }
            if ("IPv6".equalsIgnoreCase(String.valueOf(ip.get("privateIPAddressVersion")))) {
                continue;
            }
            used.computeIfAbsent(key, ignored -> new HashSet<>());
            pending.add(new Request(name(cfg), ip, key, resolve(key)));
        }
        if (output.isEmpty()) {
            return;
        }
        inventory(owner);
        // Reserve static addresses first, then retain existing dynamic claims by configuration name.
        // Only the final pass may consume new addresses, independent of the order of the PUT array.
        List<Request> dynamic = new ArrayList<>();
        for (Request req : pending) {
            if (nic && "Static".equalsIgnoreCase(String.valueOf(req.props.get("privateIPAllocationMethod")))) {
                long ip = number(ArmJson.string(req.props, "privateIPAddress", ""));
                if (req.pools.stream().noneMatch(pool -> pool.contains(ip))) {
                    throw new Invalid("PrivateIPAddressIsNotInSubnet", "Address outside usable range of " + req.subnet);
                }
                if (!used.get(req.subnet).add(ip)) {
                    throw new Invalid("PrivateIPAddressIsAllocated", "Address " + format(ip) + " is already in use");
                }
            } else {
                dynamic.add(req);
            }
        }
        for (Request req : dynamic) {
            Long old = previous.getOrDefault(req.subnet, Map.of()).get(req.name);
            if (old != null && req.pools.stream().anyMatch(pool -> pool.contains(old))
                    && used.get(req.subnet).add(old)) {
                req.props.put("privateIPAddress", format(old));
            } else {
                req.props.remove("privateIPAddress");
            }
        }
        for (Request req : dynamic) {
            if (!req.props.containsKey("privateIPAddress")) {
                req.props.put("privateIPAddress", allocate(req));
            }
        }
        props.put("ipConfigurations", output);
    }

    private String allocate(Request req) {
        Set<Long> claims = used.get(req.subnet);
        for (Pool pool : req.pools) {
            for (long ip = pool.start; ip < pool.end; ip++) {
                if (claims.add(ip)) {
                    return format(ip);
                }
            }
        }
        throw new Invalid("SubnetIsFull", "No usable IPv4 address remains in " + req.subnet);
    }
}
