package io.floci.az.services.network;

import io.floci.az.core.AzureRequest;
import io.floci.az.core.arm.ArmErrors;
import io.floci.az.core.arm.ArmJson;
import io.floci.az.core.arm.ArmResourceId;
import io.floci.az.core.arm.ArmResourceStore;
import io.floci.az.core.arm.ArmResourceStore.Stored;
import io.floci.az.core.arm.ArmResources;
import io.floci.az.core.cloud.CloudCatalog;
import io.floci.az.core.cloud.CloudProfile;
import io.floci.core.json.CoreJackson;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * {@code natGateways} and {@code publicIPPrefixes}, and what ties them to public IPs and subnets.
 *
 * <p>An association is stored once, on the side a client writes it: a gateway's {@code publicIpAddresses} and
 * {@code publicIpPrefixes}, a subnet's {@code natGateway}. The other side (a gateway's {@code subnets}, the
 * {@code natGateway} of a public IP or a prefix) is read-only on Azure and worked out on every read, so the two
 * cannot disagree, whichever request changed or removed one of them.
 *
 * <p>Statuses, codes and messages are the ones Azure answered (api-version 2025-01-01). The caller holds
 * {@link NetworkService}'s write lock around every check and the write after it.
 */
final class NatGateways {

    static final String NAT_GATEWAY_TYPE = "Microsoft.Network/natGateways";
    static final String PREFIX_TYPE = "Microsoft.Network/publicIPPrefixes";
    static final String PUBLIC_IP_TYPE = "Microsoft.Network/publicIPAddresses";

    private static final String SUBNET_TYPE = "Microsoft.Network/virtualNetworks/subnets";
    private static final String NAT_GATEWAY = "natGateway";
    private static final String SUBNETS = "subnets";
    private static final String BASIC = "Basic";
    private static final String STANDARD = "Standard";
    private static final String STANDARD_V2 = "StandardV2";
    private static final int DEFAULT_IDLE_TIMEOUT = 4;
    private static final int MAX_IDLE_TIMEOUT = 120;
    private static final int MAX_ADDRESSES = 16;

    /** A gateway property that lists public IPs or prefixes: its name, what it lists, and whether they are IPv6. */
    private record Addresses(String property, String type, boolean ipv6) {

        boolean prefixes() {
            return PREFIX_TYPE.equals(type);
        }
    }

    private static final List<Addresses> ADDRESSES = List.of(
            new Addresses("publicIpAddresses", PUBLIC_IP_TYPE, false),
            new Addresses("publicIpPrefixes", PREFIX_TYPE, false),
            new Addresses("publicIpAddressesV6", PUBLIC_IP_TYPE, true),
            new Addresses("publicIpPrefixesV6", PREFIX_TYPE, true));

    private final ArmResourceStore<Map<String, Object>> store;

    NatGateways(ArmResourceStore<Map<String, Object>> store) {
        this.store = store;
    }

    /** Whether {@code type} (a full ARM type) is one this class serves. */
    static boolean serves(String type) {
        return NAT_GATEWAY_TYPE.equalsIgnoreCase(type) || PREFIX_TYPE.equalsIgnoreCase(type);
    }

    /** GET, PUT, PATCH and DELETE of one gateway or prefix. */
    Response handle(AzureRequest request, String method, ArmResourceId rid) {
        Optional<Map<String, Object>> existing = store.get(rid).map(Stored::value);
        return switch (method) {
            case "PUT" -> put(request, rid, existing);
            case "GET" -> existing.map(this::ok).orElseGet(() -> missing(rid));
            case "PATCH" -> existing.isEmpty() ? missing(rid) : patch(request, rid);
            case "DELETE" -> existing.isEmpty() ? Response.noContent().build() : delete(rid);
            default -> Response.status(405).build();
        };
    }

    // Writes

    private Response put(AzureRequest request, ArmResourceId rid, Optional<Map<String, Object>> existing) {
        Map<String, Object> body = ArmJson.parseBodyStrict(request);
        String location = ArmJson.string(body, "location", "");
        if (location.isBlank()) {
            return ArmErrors.error(400, "LocationRequired", "The location property is required for this definition.");
        }
        CloudProfile cloud = cloud(request);
        if (existing.isPresent() && !sameLocation(cloud, String.valueOf(existing.get().get("location")), location)) {
            return ArmErrors.error(409, "InvalidResourceLocation", "The resource '" + rid.name()
                    + "' already exists in location '" + existing.get().get("location") + "' in resource group '"
                    + rid.resourceGroup() + "'. A resource with the same name cannot be created in location '"
                    + location + "'. Please select a new resource name.");
        }
        boolean gateway = NAT_GATEWAY_TYPE.equalsIgnoreCase(rid.typePath());
        String id = existing.map(NatGateways::idOf).orElse(rid.id());
        Map<String, Object> properties = new LinkedHashMap<>(ArmJson.cast(body.get("properties")));
        String sku = skuName(body);
        Optional<Response> refused = invalidSku(body)
                .or(() -> gateway
                        ? refuseGateway(id, sku, zones(body), properties, existing)
                        : refusePrefix(id, sku, properties, existing))
                .or(() -> refuseZones(cloud, rid, id, location, zones(body), existing))
                .or(() -> refuseIfMatch(request, id, existing));
        if (refused.isPresent()) {
            return refused.get();
        }

        Map<String, Object> resource = new LinkedHashMap<>();
        resource.put("name", existing.map(e -> e.get("name")).orElse(rid.name()));
        resource.put("id", id);
        resource.put("type", gateway ? NAT_GATEWAY_TYPE : PREFIX_TYPE);
        resource.put("location", location);
        if (body.get("tags") instanceof Map<?, ?> tags && !tags.isEmpty()) {
            resource.put("tags", tags);
        }
        if (!zones(body).isEmpty()) {
            resource.put("zones", zones(body));
        }
        properties.put("provisioningState", "Succeeded");
        properties.put("resourceGuid", existing.map(e -> properties(e).get("resourceGuid"))
                .orElseGet(() -> UUID.randomUUID().toString()));
        if (gateway) {
            gatewayDefaults(sku, properties);
        } else {
            prefixDefaults(id, properties);
        }
        resource.put("properties", properties);
        Map<String, Object> storedSku = new LinkedHashMap<>();
        storedSku.put("name", sku);
        storedSku.put("tier", ArmJson.string(ArmJson.cast(body.get("sku")), "tier", "Regional"));
        resource.put("sku", storedSku);
        return respond(existing.isPresent() ? 200 : 201, view(store.put(resource).value()));
    }

    private static void gatewayDefaults(String sku, Map<String, Object> properties) {
        properties.remove(SUBNETS);
        properties.putIfAbsent("idleTimeoutInMinutes", DEFAULT_IDLE_TIMEOUT);
        properties.put("scope", "Public");
        for (Addresses addresses : ADDRESSES) {
            // Azure keeps one of two equal references, and drops a slash at the end of an id.
            List<Map<String, String>> kept = distinct(properties, addresses).stream()
                    .map(target -> Map.of("id", target.id())).toList();
            if (kept.isEmpty()) {
                properties.remove(addresses.property());
            } else {
                properties.put(addresses.property(), kept);
            }
        }
        if (STANDARD_V2.equals(sku)) {
            properties.putIfAbsent("flowlogs", Map.of("logsVersions", Map.of()));
        }
    }

    private static void prefixDefaults(String id, Map<String, Object> properties) {
        properties.remove(NAT_GATEWAY);
        properties.putIfAbsent("publicIPAddressVersion", "IPv4");
        properties.putIfAbsent("ipTags", List.of());
        properties.put("ipPrefix", ipPrefix(id, isIpv6(properties), prefixLength(properties)));
    }

    /**
     * A range that stays the same for the prefix's id, aligned to its length. It is made up, as a public IP's address
     * is: nothing is allocated. IPv6 comes from the documentation range (RFC 3849).
     */
    private static String ipPrefix(String id, boolean ipv6, int length) {
        int hash = UUID.nameUUIDFromBytes(id.toLowerCase(Locale.ROOT).getBytes(StandardCharsets.UTF_8)).hashCode();
        if (ipv6) {
            return String.format(Locale.ROOT, "2001:db8:%x:%x::/%d", hash >>> 16, hash & 0xffff, length);
        }
        int aligned = hash & 0xff & -(1 << (32 - length));
        return "20.1." + (hash >>> 8 & 0xff) + "." + aligned + "/" + length;
    }

    /** {@code UpdateTags}: only {@code tags} may be sent; they replace the resource's tags, and null removes them. */
    private Response patch(AzureRequest request, ArmResourceId rid) {
        Map<String, Object> body = ArmJson.parseBodyStrict(request);
        if (body.containsKey("properties")) {
            return refuse("OnlyTagsSupportedForPatch", "PATCH request content includes properties property. Only tags "
                    + "property is currently supported.");
        }
        if (!body.containsKey("tags")) {
            return refuse("AllPropertiesAreReadOnly", "All properties in PATCH request content are read-only.");
        }
        return store.update(rid, existing -> {
            Map<String, Object> copy = new LinkedHashMap<>(existing);
            if (body.get("tags") instanceof Map<?, ?> tags && !tags.isEmpty()) {
                copy.put("tags", tags);
            } else {
                copy.remove("tags");
            }
            return copy;
        }).map(stored -> ok(stored.value())).orElseGet(() -> missing(rid));
    }

    private Response delete(ArmResourceId rid) {
        Optional<Response> refused = refuseDelete(rid);
        if (refused.isPresent()) {
            return refused.get();
        }
        store.delete(rid);
        return Response.ok().build();
    }

    // ── Refusals ──

    /** Azure's refusal to delete a gateway a subnet uses, or a public IP or prefix a gateway uses. */
    Optional<Response> refuseDelete(ArmResourceId rid) {
        if (!serves(rid.typePath()) && !PUBLIC_IP_TYPE.equalsIgnoreCase(rid.typePath())) {
            return Optional.empty();
        }
        Map<String, Object> resource = store.get(rid).map(Stored::value).orElse(null);
        if (resource == null) {
            return Optional.empty();
        }
        String id = idOf(resource);
        Links links = links();
        if (NAT_GATEWAY_TYPE.equalsIgnoreCase(rid.typePath())) {
            int subnets = links.subnets(id).size();
            return subnets == 0 ? Optional.empty() : Optional.of(refuse("CannotDeleteNatGatewayAssociatedToSubnet",
                    "NAT Gateway " + id + " is still configured on " + subnets + " subnets. Remove NAT Gateway from "
                            + "all referenced subnets and then delete NAT Gateway."));
        }
        String gateway = links.gateway(id);
        if (gateway == null) {
            return Optional.empty();
        }
        if (PREFIX_TYPE.equalsIgnoreCase(rid.typePath())) {
            return Optional.of(refuse("PublicIpPrefixInUseCannotBeDeleted", "PublicIpPrefix " + id
                    + " used by resource " + gateway + " cannot be deleted."));
        }
        return Optional.of(refuse("PublicIPAddressCannotBeDeleted", "Public IP address " + id
                + " can not be deleted since it is still allocated to resource " + gateway + ". In order to delete the "
                + "public IP, disassociate/detach the Public IP address from the resource.  To learn how to do this, "
                + "see aka.ms/deletepublicip."));
    }

    /** Azure's refusal of a subnet PUT, if any, for the {@code natGateway} its properties name. */
    Optional<Response> refuseSubnet(ArmResourceId subnetId, Map<String, Object> properties) {
        return refuseSubnet(subnetId, properties, "properties.natGateway.id", null);
    }

    /** {@link #refuseSubnet(ArmResourceId, Map)} for each subnet a VNet PUT names inline. */
    Optional<Response> refuseInlineSubnets(ArmResourceId vnetId, Map<String, Object> properties) {
        if (!(properties.get(SUBNETS) instanceof List<?> subnets)) {
            return Optional.empty();
        }
        for (int i = 0; i < subnets.size(); i++) {
            Map<String, Object> subnet = ArmJson.cast(subnets.get(i));
            String name = ArmJson.string(subnet, "name", "subnets" + (i + 1));
            Optional<ArmResourceId> subnetId = ArmResourceId.parse(vnetId.id() + "/subnets/" + name);
            if (subnetId.isEmpty()) {
                continue;
            }
            Optional<Response> refused = refuseSubnet(subnetId.get(), ArmJson.cast(subnet.get("properties")),
                    "properties.subnets[" + i + "].properties.natGateway.id", vnetId);
            if (refused.isPresent()) {
                return refused;
            }
        }
        return Optional.empty();
    }

    /** {@code inlineOf} is the VNet whose PUT carries the subnet, or null when the subnet is written on its own. */
    private Optional<Response> refuseSubnet(ArmResourceId subnetId, Map<String, Object> properties, String path,
                                            ArmResourceId inlineOf) {
        Object sent = ArmJson.cast(properties.get(NAT_GATEWAY)).get("id");
        if (sent == null) {
            return Optional.empty();
        }
        ArmResourceId gatewayId = reference(sent, NAT_GATEWAY_TYPE).orElse(null);
        if (gatewayId == null) {
            return Optional.of(refuse("LinkedInvalidPropertyId", "Property id '" + sent + "' at path '" + path
                    + "' is invalid. Expect fully qualified resource Id that start with "
                    + "'/subscriptions/{subscriptionId}' or '/providers/{resourceProviderNamespace}/'."));
        }
        Map<String, Object> gateway = store.get(gatewayId).map(Stored::value).orElse(null);
        if (gateway == null) {
            return Optional.of(inlineOf == null
                    ? error(404, "NotFound", "Resource " + gatewayId.id() + " not found.", List.of())
                    : missingInlineGateway(gatewayId, inlineOf));
        }
        String id = idOf(gateway);
        if ("GatewaySubnet".equalsIgnoreCase(subnetId.name())) {
            return Optional.of(refuse("NatGatewayCannotBeAttachedToGatewaySubnet", "NAT Gateway " + id
                    + " cannot be attached to gateway subnet " + subnetId.id() + ". Attach NAT Gateway resource to a "
                    + "subnet which is not a gateway subnet."));
        }
        ArmResourceId vnet = subnetId.parent();
        for (String used : links().subnets(id)) {
            ArmResourceId other = ArmResourceId.parse(used).orElseThrow().parent();
            if (!other.canonicalKey().equals(vnet.canonicalKey())) {
                // Azure names the VNet of the request as the one in use, and the one in use as the one being added.
                return Optional.of(refuse("PublicNGWCannotBeUsedBySubnetsBelongingToDifferentVirtualNetworks",
                        "Public NAT Gateway cannot be configured on multiple virtual networks. NAT Gateway " + id
                                + " is currently used on virtual network " + shouted(vnet, "virtualNetworks")
                                + " and cannot be added to virtual network " + shouted(other, "virtualNetworks")
                                + "."));
            }
        }
        return Optional.empty();
    }

    private static Response missingInlineGateway(ArmResourceId gatewayId, ArmResourceId vnetId) {
        String gateway = shouted(gatewayId, "natGateways");
        return error(400, "InvalidResourceReference", "Resource " + gateway + " referenced by resource " + vnetId.id()
                        + " was not found. Please make sure that the referenced resource exists, and that both "
                        + "resources are in the same region.",
                List.of(detail("NotFound", "Resource " + gateway + " not found.")));
    }

    private Optional<Response> refuseGateway(String id, String sku, List<String> zones, Map<String, Object> properties,
                                             Optional<Map<String, Object>> existing) {
        if (!STANDARD.equals(sku) && !STANDARD_V2.equals(sku)) {
            return Optional.of(refuse("SkuNameNotAllowedForNatGateway", "SKU Name specified for NAT Gateway " + id
                    + " is not allowed. Please provide a valid SKU Name."));
        }
        String current = existing.map(NatGateways::storedSku).orElse(sku);
        if (!sku.equals(current)) {
            return Optional.of(refuse("NatGatewaySkuNameCannotBeUpdated", "NAT Gateway " + id + " with SKU name "
                    + current + " cannot be updated to SKU name " + sku + "."));
        }
        if (STANDARD_V2.equals(sku) && zones.size() == 1) {
            return Optional.of(refuse("StandardV2SkuNotSupportedForZonalNatGateway", "StandardV2 NAT Gateway cannot "
                    + "have only one zone set. Please add all zones available in the region."));
        }
        if (STANDARD.equals(sku) && zones.size() > 1) {
            return Optional.of(refuse("ResourceCannotHaveMultipleZonesSpecified", "Resource " + id + " has "
                    + zones.size() + " zones specified. Only one zone can be specified for this resource."));
        }
        return refuseIdleTimeout(id, properties).or(() -> refuseAddresses(id, sku, properties));
    }

    private static Optional<Response> refuseIdleTimeout(String id, Map<String, Object> properties) {
        Object sent = properties.get("idleTimeoutInMinutes");
        if (sent == null) {
            return Optional.empty();
        }
        if (!(sent instanceof Integer minutes)) {
            return Optional.of(unreadable("InvalidJson", "Could not convert string to integer: " + sent
                    + ". Path 'properties.idleTimeoutInMinutes'."));
        }
        if (minutes < DEFAULT_IDLE_TIMEOUT || minutes > MAX_IDLE_TIMEOUT) {
            return Optional.of(refuse("NatGatewayIdleTimeoutIsOutOfRange", "NAT Gateway " + lastSegment(id)
                    + " has invalid Idle Timeout. The value must be between " + DEFAULT_IDLE_TIMEOUT + " and "
                    + MAX_IDLE_TIMEOUT + " minutes."));
        }
        return Optional.empty();
    }

    private Optional<Response> refuseAddresses(String id, String sku, Map<String, Object> properties) {
        for (Addresses addresses : ADDRESSES) {
            // Azure reads a text here as no list at all, and refuses an object. That it refuses a number or a
            // boolean too is inferred.
            Object list = properties.get(addresses.property());
            if (list != null && !(list instanceof List<?>) && !(list instanceof String)) {
                return Optional.of(unreadable("InvalidJson", "Cannot deserialize the current JSON "
                        + (list instanceof Map<?, ?> ? "object" : "value") + " because the type requires a JSON array. "
                        + "Path 'properties." + addresses.property() + "'."));
            }
            List<Object> references = references(properties, addresses.property());
            for (int i = 0; i < references.size(); i++) {
                Object sent = ArmJson.cast(references.get(i)).get("id");
                if (sent == null) {
                    return Optional.of(unreadable("MissingJsonReferenceId", "Value for reference id is missing. Path "
                            + "properties." + addresses.property() + "[" + i + "]."));
                }
                ArmResourceId target = reference(sent, addresses.type()).orElse(null);
                if (target == null) {
                    return Optional.of(unreadable("SubscriptionsPrefixMissingInJsonReferenceId", "Value of id property "
                            + "has to start with '/subscriptions/'. Provided value doesn't: " + sent
                            + ". Path properties." + addresses.property() + "[" + i + "]."));
                }
                Optional<Response> refused = refuseAddress(id, sku, addresses, target);
                if (refused.isPresent()) {
                    return refused;
                }
            }
        }
        return refuseCount(id, properties, false).or(() -> refuseCount(id, properties, true));
    }

    /** The refusal of more than 16 addresses of one IP version, those of the prefixes included. */
    private Optional<Response> refuseCount(String id, Map<String, Object> properties, boolean ipv6) {
        int single = 0;
        int inPrefixes = 0;
        for (Addresses addresses : ADDRESSES) {
            if (addresses.ipv6() != ipv6) {
                continue;
            }
            for (ArmResourceId target : distinct(properties, addresses)) {
                if (addresses.prefixes()) {
                    int length = prefixLength(properties(store.get(target).orElseThrow().value()));
                    inPrefixes += 1 << ((ipv6 ? 128 : 32) - length);
                } else {
                    single++;
                }
            }
        }
        if (single + inPrefixes <= MAX_ADDRESSES) {
            return Optional.empty();
        }
        // Recorded for IPv4. That IPv6 gets the same answer is inferred.
        String version = ipv6 ? "IPv6" : "IPv4";
        return Optional.of(refuse("ReachedLimitfor" + version + "PublicIpAddressAnd" + version
                + "PublicIpPrefixForNatGateway", "NAT Gateway can support a maximum of " + MAX_ADDRESSES + " " + version
                + " IP addresses.  NAT Gateway " + id + " references " + single + " " + version
                + " Public IP addresses and " + inPrefixes + " addresses from " + version
                + " Public IP Prefixes (Total=" + (single + inPrefixes) + ")."));
    }

    private Optional<Response> refuseAddress(String id, String sku, Addresses addresses, ArmResourceId target) {
        if (STANDARD.equals(sku) && !id.toLowerCase(Locale.ROOT).startsWith(
                "/subscriptions/" + target.subscriptionId().toLowerCase(Locale.ROOT) + "/")) {
            return Optional.of(refuse("NonStandardV2NatGatewayNotSupported", "Feature is not supported for a non "
                    + "StandardV2 NAT Gateway. " + id));
        }
        Map<String, Object> resource = store.get(target).map(Stored::value).orElse(null);
        if (resource == null) {
            return Optional.of(error(404, "NotFound", "Resource "
                    + shouted(target, lastSegment(addresses.type())) + " not found.", List.of()));
        }
        Optional<Response> mismatch = refuseMismatch(sku, addresses, resource);
        if (mismatch.isPresent()) {
            return mismatch;
        }
        String user = links().gateway(idOf(resource));
        if (user != null && !user.equalsIgnoreCase(id)) {
            return Optional.of(addresses.prefixes()
                    ? refuse("PublicIPPrefixInUse", "Resource " + id + " is referencing public IP prefix "
                            + idOf(resource) + " that is already allocated to resource " + user + ".")
                    : refuse("PublicIPAddressInUse", "Resource " + id + " is referencing public IP address "
                            + idOf(resource) + " that is already allocated to resource " + user + "."));
        }
        return Optional.empty();
    }

    /** The refusal when a gateway of {@code sku} cannot use {@code resource}, for its SKU or its IP version. */
    private static Optional<Response> refuseMismatch(String sku, Addresses addresses, Map<String, Object> resource) {
        if (!addresses.prefixes() && BASIC.equalsIgnoreCase(publicIpSku(resource))) {
            // Documented, but the code and the message are inferred: Azure no longer creates Basic public IPs.
            return Optional.of(refuse("NatGatewayCannotUseBasicSkuPublicIPAddress", "Basic SKU public IP address "
                    + idOf(resource) + " cannot be used by a NAT Gateway. Please use Standard SKU."));
        }
        boolean v2Address = STANDARD_V2.equalsIgnoreCase(storedSku(resource));
        if (STANDARD_V2.equals(sku) && !v2Address) {
            return Optional.of(addresses.prefixes()
                    ? refuse("StandardV2SkuNatGatewayRequiresPublicIPPrefixWithStandardV2Sku", "Standard SKU public IP "
                            + "prefixes can\u2019t be attached to StandardV2 SKU NAT Gateway. Please use StandardV2 "
                            + "SKU for public IP prefixes.")
                    : refuse("StandardV2SkuNatGatewayRequiresPublicIPAddressWithStandardV2Sku", "Standard SKU public "
                            + "IP addresses can\u2019t be attached to StandardV2 SKU NAT Gateway. Please use "
                            + "StandardV2 SKU for public IP addresses."));
        }
        boolean ipv6 = isIpv6(properties(resource));
        if (STANDARD_V2.equals(sku) && addresses.ipv6() != ipv6) {
            return Optional.of(ipv6
                    ? refuse("IncorrectConfigurationForIPv6AddressesOrPrefixes", "IPv6 addresses should be set in "
                            + "PublicIpAddressesV6 and IPv6 prefixes in PublicIpPrefixesV6 in standardV2 NAT Gateway.")
                    : refuse("IncorrectConfigurationForIPv4AddressesOrPrefixes", "IPv4 addresses should be set in "
                            + "PublicIpAddresses and IPv4 prefixes in PublicIpPrefixes."));
        }
        if (STANDARD.equals(sku) && (addresses.ipv6() || ipv6)) {
            return Optional.of(refuse("StandardSkuNatGatewayCannotUseIPv6PublicIPAddressesOrPrefixes", "Standard SKU "
                    + "NAT Gateway does not support IPv6. Standard SKU NAT Gateway cannot use IPv6 Public IP address / "
                    + "Public IP Prefix."));
        }
        if (STANDARD.equals(sku) && v2Address) {
            return Optional.of(refuse("StandardV2SkuPublicIPsCanOnlyBeAttachedToStandardV2SkuNatGateway",
                    "StandardV2 SKU Public IPs can only be attached to StandardV2 SKU NAT Gateway."));
        }
        return Optional.empty();
    }

    /** Azure's refusal of a PUT of a public IP with an unknown SKU, or one that changes its SKU or IP version. */
    Optional<Response> refusePublicIp(ArmResourceId rid, Map<String, Object> body) {
        // That a public IP with an unknown SKU gets a gateway's answer is inferred.
        Optional<Response> invalid = invalidSku(body);
        if (invalid.isPresent()) {
            return invalid;
        }
        Map<String, Object> existing = store.get(rid).map(Stored::value).orElse(null);
        if (existing == null) {
            return Optional.empty();
        }
        String id = idOf(existing);
        String current = publicIpSku(existing);
        String sku = publicIpSku(body);
        if (!sku.equalsIgnoreCase(current)) {
            if (STANDARD_V2.equalsIgnoreCase(sku)) {
                return Optional.of(refuse("PublicIPSkuCannotUpgradeFromStandardToStandardV2", "PublicIp " + id
                        + " cannot upgrade from standard SKU to standardV2 SKU in this region. Please use standard SKU "
                        + "publicIp."));
            }
            if (!BASIC.equalsIgnoreCase(current)) {
                return Optional.of(refuse("PublicIPSKUCannotDowngradeUnlessUpgraded", "PublicIP " + id + " SKU cannot "
                        + "downgrade unless SKU has upgraded from Basic to Standard before."));
            }
        }
        boolean wasIpv6 = isIpv6(properties(existing));
        if (wasIpv6 != isIpv6(ArmJson.cast(body.get("properties")))) {
            return Optional.of(refuse("CannotChangePublicIpAddressVersionForExistingPublicIp", "Cannot change "
                    + "publicIpAddressVersion from '" + (wasIpv6 ? "IPv6" : "IPv4") + "' to '"
                    + (wasIpv6 ? "IPv4" : "IPv6") + "' for the existing PublicIp '" + id + "'."));
        }
        return Optional.empty();
    }

    /** A public IP without a SKU is {@code Basic} on Azure. */
    private static String publicIpSku(Map<String, Object> publicIp) {
        String sku = storedSku(publicIp);
        return sku == null ? BASIC : sku;
    }

    private static Optional<Response> refusePrefix(String id, String sku, Map<String, Object> properties,
                                                   Optional<Map<String, Object>> existing) {
        if (sku == null || BASIC.equals(sku)) {
            return Optional.of(refuse("PublicIpPrefixFeatureBasicSkuNotAllowed",
                    "Basic sku is not supported for Public IP Prefix " + id + "."));
        }
        Object sent = properties.get("prefixLength");
        if (sent != null && !(sent instanceof Integer)) {
            return Optional.of(unreadable("InvalidJson", "Could not convert string to integer: " + sent
                    + ". Path 'properties.prefixLength'."));
        }
        int length = prefixLength(properties);
        boolean ipv6 = isIpv6(properties);
        int longest = ipv6 ? 127 : 31;
        int shortest = longest - 3;
        if (length < shortest || length > longest) {
            return Optional.of(refuse("SpecifiedPrefixLengthNotSupported", "Specified PrefixLength " + length
                    + " for PublicIpPrefix " + id + " is outside limits. Minimum PrefixLength " + shortest
                    + " Maximum PrefixLength " + longest + "."));
        }
        boolean skuChanges = existing.isPresent() && !sku.equals(storedSku(existing.get()));
        if (skuChanges && STANDARD_V2.equals(sku)) {
            return Optional.of(refuse("PublicIPPrefixSkuCannotUpgradeFromStandardToStandardV2", "PublicIpPrefix " + id
                    + " cannot upgrade from standard SKU to standardV2 SKU in this region. Please use standard SKU "
                    + "publicIpPrefix."));
        }
        // The lengths of the two IP versions do not overlap, so this also keeps the version. That a change
        // from StandardV2 to Standard gets the same answer is inferred.
        if (skuChanges || existing.isPresent() && prefixLength(properties(existing.get())) != length) {
            return Optional.of(refuse("ExistingPublicIpPrefixCannotBeModified",
                    "Cannot modify existing PublicIpPrefix " + id + "."));
        }
        return Optional.empty();
    }

    private static Optional<Response> refuseZones(CloudProfile cloud, ArmResourceId rid, String id, String location,
                                                  List<String> zones, Optional<Map<String, Object>> existing) {
        String region = CloudCatalog.normalizeLocation(cloud, location);
        List<String> supported = cloud.locations().stream().filter(known -> known.name().equals(region)).findFirst()
                .map(known -> known.zones().value()).orElse(null);
        List<String> unknown = supported == null ? List.of()
                : zones.stream().filter(zone -> !supported.contains(zone)).toList();
        if (!unknown.isEmpty()) {
            return Optional.of(ArmErrors.error(400, "InvalidAvailabilityZone", "The zone(s) '"
                    + String.join(",", unknown) + "' for resource '" + rid.typePath() + "/" + rid.name()
                    + "' is not supported. The supported zones for location '" + region + "' are '"
                    + String.join(",", supported) + "'"));
        }
        List<String> current = existing.map(NatGateways::zones).orElse(zones);
        if (!Set.copyOf(current).equals(Set.copyOf(zones))) {
            return Optional.of(refuse("ResourceAvailabilityZonesCannotBeModified", "Resource " + id
                    + " has an existing availability zone constraint " + String.join(", ", current)
                    + " and the request has availability zone constraint " + String.join(", ", zones)
                    + ", which do not match. Zones cannot be added/updated/removed once the resource is created. The "
                    + "resource cannot be updated from regional to zonal or vice-versa."));
        }
        return Optional.empty();
    }

    private Optional<Response> refuseIfMatch(AzureRequest request, String id, Optional<Map<String, Object>> existing) {
        String sent = request.headers() == null ? null : request.headers().getHeaderString("If-Match");
        if (sent == null || "*".equals(sent) || existing.isEmpty()) {
            return Optional.empty();
        }
        Object current = view(existing.get()).get("etag");
        if (sent.equals(current)) {
            return Optional.empty();
        }
        return Optional.of(error(412, "PreconditionFailed", "Precondition failed.",
                List.of(detail("PreconditionFailedEtagMismatch", "Etag provided in if-match header " + sent
                        + " does not match etag " + current + " of resource " + id + " in NRP data store."))));
    }

    private static Optional<Response> invalidSku(Map<String, Object> body) {
        Object sent = ArmJson.cast(body.get("sku")).get("name");
        if (sent == null || skuName(body) != null) {
            return Optional.empty();
        }
        return Optional.of(unreadable("InvalidJson", "Error converting value \"" + sent + "\" to type "
                + "'Microsoft.WindowsAzure.Networking.Nrp.Frontend.Contract.Csm.Public.SlbResourceSkuName'. "
                + "Path 'sku.name'."));
    }

    // ── Reads ──

    /** {@code resource} as a response shows it, with the associations stored on the other side filled in. */
    Map<String, Object> view(Map<String, Object> resource) {
        return views(List.of(resource)).getFirst();
    }

    /** {@link #view} of each resource, reading the associations once. */
    List<Map<String, Object>> views(List<Map<String, Object>> resources) {
        Links links = null;
        List<Map<String, Object>> views = new ArrayList<>(resources.size());
        for (Map<String, Object> resource : resources) {
            String type = String.valueOf(resource.get("type"));
            if (!serves(type) && !PUBLIC_IP_TYPE.equalsIgnoreCase(type)) {
                views.add(ArmResources.stripInternal(resource));
                continue;
            }
            if (links == null) {
                links = links();
            }
            views.add(view(resource, type, idOf(resource), links));
        }
        return views;
    }

    private static Map<String, Object> view(Map<String, Object> resource, String type, String id, Links links) {
        Map<String, Object> view = new LinkedHashMap<>(ArmResources.stripInternal(resource));
        Map<String, Object> properties = new LinkedHashMap<>(properties(resource));
        view.put("properties", properties);
        if (NAT_GATEWAY_TYPE.equalsIgnoreCase(type)) {
            Set<String> subnets = links.subnets(id);
            if (!subnets.isEmpty()) {
                properties.put(SUBNETS, subnets.stream().map(subnet -> Map.of("id", subnet)).toList());
            }
        } else if (links.gateway(id) != null) {
            properties.put(NAT_GATEWAY, Map.of("id", links.gateway(id)));
        }
        if (serves(type)) {
            // Azure keeps the etag when a PUT changes nothing, and changes it when an association does.
            byte[] content = CoreJackson.jsonMapper().writeValueAsString(view).getBytes(StandardCharsets.UTF_8);
            view.put("etag", "W/\"" + UUID.nameUUIDFromBytes(content) + "\"");
        }
        return view;
    }

    /**
     * The associations in the store, keyed by id in lower case.
     *
     * @param subnetsOf a gateway's subnets, in id order so that its etag does not depend on the store's
     * @param gatewayOf the gateway that uses a public IP or a prefix
     */
    private record Links(Map<String, Set<String>> subnetsOf, Map<String, String> gatewayOf) {

        Set<String> subnets(String gatewayId) {
            return subnetsOf.getOrDefault(gatewayId.toLowerCase(Locale.ROOT), Set.of());
        }

        String gateway(String addressId) {
            return gatewayOf.get(addressId.toLowerCase(Locale.ROOT));
        }
    }

    /** Reads every subscription, since a reference may name a resource in another one. */
    private Links links() {
        Map<String, Set<String>> subnetsOf = new LinkedHashMap<>();
        Map<String, String> gatewayOf = new LinkedHashMap<>();
        for (Stored<Map<String, Object>> stored : store.all()) {
            Map<String, Object> resource = stored.value();
            String type = String.valueOf(resource.get("type"));
            Map<String, Object> properties = properties(resource);
            if (SUBNET_TYPE.equalsIgnoreCase(type)) {
                if (ArmJson.cast(properties.get(NAT_GATEWAY)).get("id") instanceof String gateway) {
                    subnetsOf.computeIfAbsent(gateway.toLowerCase(Locale.ROOT), key -> new TreeSet<>())
                            .add(idOf(resource));
                }
            } else if (NAT_GATEWAY_TYPE.equalsIgnoreCase(type)) {
                for (Addresses addresses : ADDRESSES) {
                    for (Object reference : references(properties, addresses.property())) {
                        gatewayOf.put(String.valueOf(ArmJson.cast(reference).get("id")).toLowerCase(Locale.ROOT),
                                idOf(resource));
                    }
                }
            }
        }
        return new Links(subnetsOf, gatewayOf);
    }

    // ── Helpers ──

    private Response ok(Map<String, Object> resource) {
        return respond(200, view(resource));
    }

    private static Response respond(int status, Map<String, Object> view) {
        return Response.status(status).entity(view).type(MediaType.APPLICATION_JSON)
                .header("ETag", view.get("etag")).build();
    }

    private static Response missing(ArmResourceId rid) {
        return ArmErrors.notFound("The Resource '" + rid.typePath() + "/" + rid.name() + "' under resource group '"
                + rid.resourceGroup() + "' was not found. For more details please go to "
                + "https://aka.ms/ARMResourceNotFoundFix");
    }

    private static Response refuse(String code, String message) {
        return error(400, code, message, List.of());
    }

    private static Response unreadable(String code, String message) {
        return error(400, "InvalidRequestFormat", "Cannot parse the request.", List.of(detail(code, message)));
    }

    private static Map<String, Object> detail(String code, String message) {
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("code", code);
        detail.put("message", message);
        return detail;
    }

    /** The Network resource provider's error body, which always carries {@code details}. */
    private static Response error(int status, String code, String message, List<Map<String, Object>> details) {
        Map<String, Object> error = new LinkedHashMap<>();
        error.put("code", code);
        error.put("message", message);
        error.put("details", details);
        return Response.status(status).entity(Map.of("error", error)).type(MediaType.APPLICATION_JSON).build();
    }

    /** The id {@code sent} holds when it names one resource of {@code type}. */
    private static Optional<ArmResourceId> reference(Object sent, String type) {
        return sent instanceof String text
                ? ArmResourceId.parse(text).filter(id -> type.equalsIgnoreCase(id.typePath()) && !id.isCollection()
                        && id.subscriptionId() != null && id.resourceGroup() != null)
                : Optional.empty();
    }

    /** {@code id} the way some of Azure's messages write it, its resource group and name in capitals. */
    private static String shouted(ArmResourceId id, String type) {
        return "/subscriptions/" + id.subscriptionId() + "/resourceGroups/"
                + id.resourceGroup().toUpperCase(Locale.ROOT) + "/providers/Microsoft.Network/" + type + "/"
                + id.name().toUpperCase(Locale.ROOT);
    }

    /** The sku name the body sends in Azure's casing, or null when it sends none or one Azure does not know. */
    private static String skuName(Map<String, Object> body) {
        Object sent = ArmJson.cast(body.get("sku")).get("name");
        for (String known : List.of(STANDARD, STANDARD_V2, BASIC)) {
            if (sent instanceof String name && known.equalsIgnoreCase(name)) {
                return known;
            }
        }
        return null;
    }

    private static String storedSku(Map<String, Object> resource) {
        return ArmJson.string(ArmJson.cast(resource.get("sku")), "name", null);
    }

    private static List<String> zones(Map<String, Object> resource) {
        return resource.get("zones") instanceof List<?> zones
                ? zones.stream().map(String::valueOf).collect(Collectors.toList())
                : List.of();
    }

    private static List<Object> references(Map<String, Object> properties, String property) {
        return properties.get(property) instanceof List<?> list ? new ArrayList<>(list) : List.of();
    }

    /** The resources a list names, each once. */
    private static Collection<ArmResourceId> distinct(Map<String, Object> properties, Addresses addresses) {
        Map<String, ArmResourceId> targets = new LinkedHashMap<>();
        for (Object sent : references(properties, addresses.property())) {
            reference(ArmJson.cast(sent).get("id"), addresses.type())
                    .ifPresent(target -> targets.putIfAbsent(target.canonicalKey(), target));
        }
        return targets.values();
    }

    /** A subnet's {@code natGateway} as Azure stores it: no slash at the end of its id, and no null. */
    static void normalizeSubnet(Map<String, Object> properties) {
        properties.remove(NAT_GATEWAY, null);
        reference(ArmJson.cast(properties.get(NAT_GATEWAY)).get("id"), NAT_GATEWAY_TYPE)
                .ifPresent(gateway -> properties.put(NAT_GATEWAY, Map.of("id", gateway.id())));
    }

    private static boolean isIpv6(Map<String, Object> properties) {
        return "IPv6".equalsIgnoreCase(ArmJson.string(properties, "publicIPAddressVersion", null));
    }

    private static int prefixLength(Map<String, Object> properties) {
        return properties.get("prefixLength") instanceof Integer length ? length : 0;
    }

    private static Map<String, Object> properties(Map<String, Object> resource) {
        return ArmJson.cast(resource.get("properties"));
    }

    private static String idOf(Map<String, Object> resource) {
        return String.valueOf(resource.get("id"));
    }

    private static String lastSegment(String path) {
        return path.substring(path.lastIndexOf('/') + 1);
    }

    private static CloudProfile cloud(AzureRequest request) {
        return request.scope() == null
                ? CloudCatalog.forNameOrPublic(CloudCatalog.PUBLIC_CLOUD)
                : request.scope().cloud();
    }

    private static boolean sameLocation(CloudProfile cloud, String stored, String sent) {
        return CloudCatalog.normalizeLocation(cloud, stored).equals(CloudCatalog.normalizeLocation(cloud, sent));
    }
}
