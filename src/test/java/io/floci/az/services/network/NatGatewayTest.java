package io.floci.az.services.network;

import io.floci.az.core.AzureRequest;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import jakarta.inject.Inject;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.containsInAnyOrder;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasKey;
import static org.hamcrest.Matchers.matchesPattern;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.notNullValue;
import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** The statuses, codes and messages asserted here are the ones Azure answered (Microsoft.Network 2025-01-01). */
@QuarkusTest
@DisplayName("Network: NAT gateways, public IP prefixes and their associations")
class NatGatewayTest {

    private static final String SUB = "/subscriptions/sub-nat/resourceGroups/";
    private static final String BASE = SUB + "rg-nat/providers/Microsoft.Network/";
    private static final String API = "?api-version=2025-01-01";

    @Inject
    NetworkService service;

    @BeforeEach
    void reset() {
        given().post("/_floci/state/reset").then().statusCode(200);
    }

    private static ValidatableResponse put(String path, String body) {
        return given().contentType("application/json").body(body).when().put(BASE + path + API).then();
    }

    private static ValidatableResponse get(String path) {
        return given().when().get(BASE + path + API).then();
    }

    private static ValidatableResponse patch(String path, String body) {
        return given().contentType("application/json").body(body).when().patch(BASE + path + API).then();
    }

    private static ValidatableResponse delete(String path) {
        return given().when().delete(BASE + path + API).then();
    }

    private static void refused(ValidatableResponse answer, int status, String code, String message) {
        answer.statusCode(status).body("error.code", equalTo(code)).body("error.message", equalTo(message));
    }

    private static String id(String path) {
        return BASE + path;
    }

    private static String shouted(String type, String name) {
        return SUB + "RG-NAT/providers/Microsoft.Network/" + type + "/" + name;
    }

    private static String refs(String... paths) {
        return Stream.of(paths).map(path -> "{\"id\":\"" + id(path) + "\"}").collect(Collectors.joining(",", "[", "]"));
    }

    private static ValidatableResponse gateway(String name, String sku, String properties) {
        return put("natGateways/" + name,
            "{\"location\":\"eastus2\",\"sku\":{\"name\":\"" + sku + "\"},\"properties\":{" + properties + "}}");
    }

    private static ValidatableResponse zonedGateway(String name, String sku, String zones) {
        return put("natGateways/" + name, "{\"location\":\"eastus2\",\"sku\":{\"name\":\"" + sku + "\"},\"zones\":"
            + zones + ",\"properties\":{}}");
    }

    private static void publicIp(String name, String sku, String version) {
        put("publicIPAddresses/" + name, "{\"location\":\"eastus2\",\"sku\":{\"name\":\"" + sku + "\"},\"properties\":"
            + "{\"publicIPAllocationMethod\":\"Static\",\"publicIPAddressVersion\":\"" + version + "\"}}")
            .statusCode(200);
    }

    private static ValidatableResponse prefix(String name, String sku, String properties) {
        return put("publicIPPrefixes/" + name,
            "{\"location\":\"eastus2\",\"sku\":{\"name\":\"" + sku + "\"},\"properties\":{" + properties + "}}");
    }

    private static void vnet(String name) {
        put("virtualNetworks/" + name, "{\"location\":\"eastus2\",\"properties\":"
            + "{\"addressSpace\":{\"addressPrefixes\":[\"10.1.0.0/16\"]}}}").statusCode(200);
    }

    private static ValidatableResponse subnet(String vnet, String name, String gatewayId) {
        return put("virtualNetworks/" + vnet + "/subnets/" + name, "{\"properties\":{\"addressPrefix\":\"10.1.1.0/24\""
            + (gatewayId == null ? "" : ",\"natGateway\":{\"id\":\"" + gatewayId + "\"}") + "}}");
    }

    // ── Gateways ──

    @Test
    void aGatewayIsCreatedReadListedReplacedAndDeleted() {
        String guid = put("natGateways/g1", "{\"location\":\"eastus2\",\"sku\":{\"name\":\"standard\"},"
                + "\"tags\":{\"t\":\"1\"},\"properties\":{\"subnets\":" + refs("virtualNetworks/x/subnets/y") + "}}")
            .statusCode(201)
            .header("ETag", matchesPattern("W/\"[0-9a-f-]{36}\""))
            .body("id", equalTo(id("natGateways/g1")))
            .body("name", equalTo("g1"))
            .body("type", equalTo("Microsoft.Network/natGateways"))
            .body("location", equalTo("eastus2"))
            .body("sku.name", equalTo("Standard"))
            .body("sku.tier", equalTo("Regional"))
            .body("tags.t", equalTo("1"))
            .body("zones", nullValue())
            .body("properties.provisioningState", equalTo("Succeeded"))
            .body("properties.idleTimeoutInMinutes", equalTo(4))
            .body("properties.scope", equalTo("Public"))
            .body("properties.flowlogs", nullValue())
            .body("properties.subnets", nullValue())
            .body("properties.publicIpAddresses", nullValue())
            .extract().path("properties.resourceGuid");

        gateway("g1", "Standard", "\"idleTimeoutInMinutes\":120").statusCode(200)
            .body("properties.idleTimeoutInMinutes", equalTo(120))
            .body("properties.resourceGuid", equalTo(guid))
            .body("tags", nullValue());
        get("natGateways/G1").statusCode(200).body("name", equalTo("g1"))
            .body("properties.idleTimeoutInMinutes", equalTo(120));
        get("natGateways").statusCode(200).body("value.name", contains("g1")).body("value[0].etag", notNullValue());
        given().when().get("/subscriptions/sub-nat/providers/Microsoft.Network/natGateways" + API)
            .then().statusCode(200).body("value.name", contains("g1"));

        delete("natGateways/g1").statusCode(200);
        get("natGateways").statusCode(200).body("value", empty());
    }

    @Test
    void aMissingGatewayIsNotFoundAndItsDeleteHasNoContent() {
        String message = "The Resource 'Microsoft.Network/natGateways/none' under resource group 'rg-nat' was not "
            + "found. "
            + "For more details please go to https://aka.ms/ARMResourceNotFoundFix";
        refused(get("natGateways/none"), 404, "ResourceNotFound", message);
        refused(patch("natGateways/none", "{\"tags\":{}}"), 404, "ResourceNotFound", message);
        delete("natGateways/none").statusCode(204);
    }

    @Test
    void aStandardV2GatewayShowsItsFlowLogsAndTakesSeveralZones() {
        zonedGateway("gv", "StandardV2", "[\"1\",\"2\",\"3\",\"4\"]").statusCode(201)
            .body("sku.name", equalTo("StandardV2"))
            .body("zones", contains("1", "2", "3", "4"))
            .body("properties.flowlogs.logsVersions", notNullValue());
        refused(zonedGateway("gv2", "StandardV2", "[\"1\"]"), 400, "StandardV2SkuNotSupportedForZonalNatGateway",
            "StandardV2 NAT Gateway cannot have only one zone set. Please add all zones available in the region.");
    }

    @Test
    void zonesAreCheckedAndCannotChange() {
        zonedGateway("gz", "Standard", "[\"1\"]").statusCode(201).body("zones", contains("1"));
        refused(zonedGateway("g2", "Standard", "[\"1\",\"2\"]"), 400, "ResourceCannotHaveMultipleZonesSpecified",
            "Resource " + id("natGateways/g2") + " has 2 zones specified. Only one zone can be specified for this "
                + "resource.");
        refused(zonedGateway("g2", "Standard", "[\"9\"]"), 400, "InvalidAvailabilityZone",
            "The zone(s) '9' for resource 'Microsoft.Network/natGateways/g2' is not supported. The supported zones for "
                + "location 'eastus2' are '1,2,3,4'");
        get("natGateways/g2").statusCode(404);

        gateway("g1", "Standard", "").statusCode(201);
        refused(zonedGateway("g1", "Standard", "[\"1\"]"), 400, "ResourceAvailabilityZonesCannotBeModified",
            "Resource " + id("natGateways/g1") + " has an existing availability zone constraint  and the request has "
                + "availability zone constraint 1, which do not match. Zones cannot be added/updated/removed once the "
                + "resource is created. The resource cannot be updated from regional to zonal or vice-versa.");
    }

    @Test
    void theLocationIsRequiredAndCannotChange() {
        refused(put("natGateways/g1", "{\"sku\":{\"name\":\"Standard\"}}"), 400, "LocationRequired",
            "The location property is required for this definition.");
        gateway("g1", "Standard", "").statusCode(201);
        put("natGateways/g1", "{\"location\":\"East US 2\",\"sku\":{\"name\":\"Standard\"}}").statusCode(200);
        gateway("g1", "Standard", "").statusCode(200);
        refused(put("natGateways/g1", "{\"location\":\"westus2\",\"sku\":{\"name\":\"Standard\"}}"), 409,
            "InvalidResourceLocation", "The resource 'g1' already exists in location 'eastus2' in resource group "
                + "'rg-nat'. A resource with the same name cannot be created in location 'westus2'. Please select a "
                + "new "
                + "resource name.");
    }

    @Test
    void theSkuIsRequiredKnownAndCannotChange() {
        String noSku = "SKU Name specified for NAT Gateway " + id("natGateways/g1") + " is not allowed. Please "
            + "provide a "
            + "valid SKU Name.";
        refused(put("natGateways/g1", "{\"location\":\"eastus2\"}"), 400, "SkuNameNotAllowedForNatGateway", noSku);
        refused(gateway("g1", "Basic", ""), 400, "SkuNameNotAllowedForNatGateway", noSku);
        gateway("g1", "Nope", "").statusCode(400).body("error.code", equalTo("InvalidRequestFormat"))
            .body("error.details[0].code", equalTo("InvalidJson"))
            .body("error.details[0].message", containsString("Error converting value \"Nope\""));
        gateway("g1", "Standard", "").statusCode(201);
        refused(gateway("g1", "StandardV2", ""), 400, "NatGatewaySkuNameCannotBeUpdated", "NAT Gateway "
            + id("natGateways/g1") + " with SKU name Standard cannot be updated to SKU name StandardV2.");
    }

    @Test
    void theIdleTimeoutIsFourTo120Minutes() {
        for (int minutes : new int[] {3, 121}) {
            refused(gateway("g1", "Standard", "\"idleTimeoutInMinutes\":" + minutes), 400,
                "NatGatewayIdleTimeoutIsOutOfRange",
                "NAT Gateway g1 has invalid Idle Timeout. The value must be between 4 and 120 minutes.");
        }
        gateway("g1", "Standard", "\"idleTimeoutInMinutes\":\"x\"").statusCode(400)
            .body("error.code", equalTo("InvalidRequestFormat"))
            .body("error.details[0].message", containsString("Could not convert string to integer: x."));
        gateway("g1", "Standard", "\"idleTimeoutInMinutes\":null").statusCode(201)
            .body("properties.idleTimeoutInMinutes", equalTo(4));
    }

    @Test
    void patchTakesTagsOnly() {
        gateway("g1", "Standard", "\"idleTimeoutInMinutes\":10").statusCode(201);
        patch("natGateways/g1", "{\"tags\":{\"b\":\"2\"}}").statusCode(200).body("tags.b", equalTo("2"))
            .body("properties.idleTimeoutInMinutes", equalTo(10));
        refused(patch("natGateways/g1", "{}"), 400, "AllPropertiesAreReadOnly",
            "All properties in PATCH request content are read-only.");
        refused(patch("natGateways/g1", "{\"tags\":{},\"properties\":{\"idleTimeoutInMinutes\":5}}"), 400,
            "OnlyTagsSupportedForPatch",
            "PATCH request content includes properties property. Only tags property is currently supported.");
        get("natGateways/g1").body("tags.b", equalTo("2"));
        patch("natGateways/g1", "{\"tags\":null}").statusCode(200).body("tags", nullValue());
        get("natGateways/g1").body("tags", nullValue());
    }

    @Test
    void theEtagFollowsTheContentAndIfMatchIsChecked() {
        String created = gateway("g1", "Standard", "").statusCode(201).extract().path("etag");
        gateway("g1", "Standard", "").statusCode(200).body("etag", equalTo(created)).header("ETag", created);
        vnet("v1");
        subnet("v1", "a", id("natGateways/g1")).statusCode(200);
        String attached = get("natGateways/g1").extract().path("etag");
        assertNotEquals(created, attached);

        String body = "{\"location\":\"eastus2\",\"sku\":{\"name\":\"Standard\"},\"properties\":{}}";
        given().contentType("application/json").header("If-Match", created).body(body)
            .when().put(BASE + "natGateways/g1" + API).then().statusCode(412)
            .body("error.code", equalTo("PreconditionFailed"))
            .body("error.message", equalTo("Precondition failed."))
            .body("error.details[0].code", equalTo("PreconditionFailedEtagMismatch"))
            .body("error.details[0].message", equalTo("Etag provided in if-match header " + created + " does not match "
                + "etag " + attached + " of resource " + id("natGateways/g1") + " in NRP data store."));
        for (String match : List.of(attached, "*")) {
            given().contentType("application/json").header("If-Match", match).body(body)
                .when().put(BASE + "natGateways/g1" + API).then().statusCode(200);
        }
    }

    // ── Public IPs and prefixes ──

    @Test
    void publicIpsAndPrefixesShowTheGatewayThatUsesThem() {
        publicIp("ip1", "Standard", "IPv4");
        prefix("px1", "Standard", "\"prefixLength\":31").statusCode(201).body("properties.natGateway", nullValue());
        gateway("g1", "Standard", "\"publicIpAddresses\":" + refs("publicIPAddresses/IP1") + ",\"publicIpPrefixes\":"
                + refs("publicIPPrefixes/px1")).statusCode(201)
            .body("properties.publicIpAddresses.id", contains(id("publicIPAddresses/IP1")))
            .body("properties.publicIpPrefixes.id", contains(id("publicIPPrefixes/px1")));

        get("publicIPAddresses/ip1").body("properties.natGateway.id", equalTo(id("natGateways/g1")));
        get("publicIPAddresses").body("value[0].properties.natGateway.id", equalTo(id("natGateways/g1")));
        get("publicIPPrefixes/px1").body("properties.natGateway.id", equalTo(id("natGateways/g1")));

        // A client that echoes a public IP it read sends the back-reference, which must not outlive the association.
        String echoed = get("publicIPAddresses/ip1").extract().asString();
        put("publicIPAddresses/ip1", echoed).statusCode(200)
            .body("properties.natGateway.id", equalTo(id("natGateways/g1")));
        put("publicIPPrefixes/px1", get("publicIPPrefixes/px1").extract().asString()).statusCode(200);
        gateway("g1", "Standard", "\"publicIpAddresses\":[],\"publicIpPrefixes\":[]").statusCode(200)
            .body("properties.publicIpAddresses", nullValue()).body("properties.publicIpPrefixes", nullValue());
        get("publicIPAddresses/ip1").statusCode(200).body("properties.natGateway", nullValue());
        get("publicIPPrefixes/px1").statusCode(200).body("properties.natGateway", nullValue());
    }

    @Test
    void anAddressInUseIsRefusedToAnotherGatewayAndCannotBeDeleted() {
        publicIp("ip1", "Standard", "IPv4");
        prefix("px1", "Standard", "\"prefixLength\":31").statusCode(201);
        String both = "\"publicIpAddresses\":" + refs("publicIPAddresses/ip1") + ",\"publicIpPrefixes\":"
            + refs("publicIPPrefixes/px1");
        gateway("g1", "Standard", both).statusCode(201);
        gateway("g1", "Standard", both).statusCode(200);

        refused(gateway("g2", "Standard", "\"publicIpAddresses\":" + refs("publicIPAddresses/ip1")), 400,
            "PublicIPAddressInUse", "Resource " + id("natGateways/g2") + " is referencing public IP address "
                + id("publicIPAddresses/ip1") + " that is already allocated to resource " + id("natGateways/g1") + ".");
        refused(gateway("g2", "Standard", "\"publicIpPrefixes\":" + refs("publicIPPrefixes/px1")), 400,
            "PublicIPPrefixInUse", "Resource " + id("natGateways/g2") + " is referencing public IP prefix "
                + id("publicIPPrefixes/px1") + " that is already allocated to resource " + id("natGateways/g1") + ".");
        refused(delete("publicIPAddresses/ip1"), 400, "PublicIPAddressCannotBeDeleted", "Public IP address "
            + id("publicIPAddresses/ip1") + " can not be deleted since it is still allocated to resource "
            + id("natGateways/g1") + ". In order to delete the public IP, disassociate/detach the Public IP address "
            + "from "
            + "the resource.  To learn how to do this, see aka.ms/deletepublicip.");
        refused(delete("publicIPPrefixes/px1"), 400, "PublicIpPrefixInUseCannotBeDeleted", "PublicIpPrefix "
            + id("publicIPPrefixes/px1") + " used by resource " + id("natGateways/g1") + " cannot be deleted.");

        delete("natGateways/g1").statusCode(200);
        delete("publicIPAddresses/ip1").statusCode(200);
        delete("publicIPPrefixes/px1").statusCode(200);
        get("publicIPPrefixes/px1").statusCode(404);
    }

    @Test
    void aReferenceToNothingIsRefused() {
        refused(gateway("g1", "Standard", "\"publicIpAddresses\":" + refs("publicIPAddresses/none")), 404, "NotFound",
            "Resource " + shouted("publicIPAddresses", "NONE") + " not found.");
        refused(gateway("g1", "Standard", "\"publicIpPrefixes\":" + refs("publicIPPrefixes/none")), 404, "NotFound",
            "Resource " + shouted("publicIPPrefixes", "NONE") + " not found.");
        gateway("g1", "Standard", "\"publicIpAddresses\":[{\"id\":\"nope\"}]").statusCode(400)
            .body("error.code", equalTo("InvalidRequestFormat"))
            .body("error.details[0].code", equalTo("SubscriptionsPrefixMissingInJsonReferenceId"))
            .body("error.details[0].message", equalTo("Value of id property has to start with '/subscriptions/'. "
                + "Provided value doesn't: nope. Path properties.publicIpAddresses[0]."));
        get("natGateways/g1").statusCode(404);
    }

    @Test
    void theSkuAndVersionOfAnAddressMustSuitTheGateway() {
        publicIp("ip1", "Standard", "IPv4");
        publicIp("ip6", "Standard", "IPv6");
        publicIp("ipv2", "StandardV2", "IPv4");
        publicIp("ip6v2", "StandardV2", "IPv6");
        prefix("px1", "Standard", "\"prefixLength\":31").statusCode(201);
        prefix("pxv2", "StandardV2", "\"prefixLength\":31").statusCode(201);

        refused(gateway("gv", "StandardV2", "\"publicIpAddresses\":" + refs("publicIPAddresses/ip1")), 400,
            "StandardV2SkuNatGatewayRequiresPublicIPAddressWithStandardV2Sku", "Standard SKU public IP addresses "
                + "can\u2019t be attached to StandardV2 SKU NAT Gateway. Please use StandardV2 SKU for public IP "
                + "addresses.");
        refused(gateway("gv", "StandardV2", "\"publicIpPrefixes\":" + refs("publicIPPrefixes/px1")), 400,
            "StandardV2SkuNatGatewayRequiresPublicIPPrefixWithStandardV2Sku", "Standard SKU public IP prefixes "
                + "can\u2019t be attached to StandardV2 SKU NAT Gateway. Please use StandardV2 SKU for public IP "
                + "prefixes.");
        refused(gateway("g1", "Standard", "\"publicIpAddresses\":" + refs("publicIPAddresses/ipv2")), 400,
            "StandardV2SkuPublicIPsCanOnlyBeAttachedToStandardV2SkuNatGateway",
            "StandardV2 SKU Public IPs can only be attached to StandardV2 SKU NAT Gateway.");
        for (String[] bad : new String[][] {{"publicIpAddresses", "ip6"}, {"publicIpAddressesV6", "ip6"},
            {"publicIpAddressesV6", "ip1"}}) {
            refused(gateway("g1", "Standard", "\"" + bad[0] + "\":" + refs("publicIPAddresses/" + bad[1])), 400,
                "StandardSkuNatGatewayCannotUseIPv6PublicIPAddressesOrPrefixes", "Standard SKU NAT Gateway does not "
                    + "support IPv6. Standard SKU NAT Gateway cannot use IPv6 Public IP address / Public IP Prefix.");
        }
        gateway("gv", "StandardV2", "\"publicIpAddresses\":" + refs("publicIPAddresses/ipv2") + ",\"publicIpPrefixes\":"
            + refs("publicIPPrefixes/pxv2") + ",\"publicIpAddressesV6\":" + refs("publicIPAddresses/ip6v2"))
            .statusCode(201).body("properties.publicIpAddressesV6.id", contains(id("publicIPAddresses/ip6v2")));
        get("publicIPAddresses/ip6v2").body("properties.natGateway.id", equalTo(id("natGateways/gv")));
    }

    @Test
    void aPrefixHasAFixedLengthAndRange() {
        String range = prefix("px1", "Standard", "\"prefixLength\":28").statusCode(201)
            .body("type", equalTo("Microsoft.Network/publicIPPrefixes"))
            .body("sku.tier", equalTo("Regional"))
            .body("properties.publicIPAddressVersion", equalTo("IPv4"))
            .body("properties.ipTags", empty())
            .body("properties.resourceGuid", notNullValue())
            .extract().path("properties.ipPrefix");
        String[] parts = range.split("[./]");
        assertEquals(0, Integer.parseInt(parts[3]) % 16, range);
        assertEquals("28", parts[4]);
        prefix("px1", "Standard", "\"prefixLength\":28").statusCode(200).body("properties.ipPrefix", equalTo(range));
        refused(prefix("px1", "Standard", "\"prefixLength\":29"), 400, "ExistingPublicIpPrefixCannotBeModified",
            "Cannot modify existing PublicIpPrefix " + id("publicIPPrefixes/px1") + ".");
        prefix("px6", "Standard", "\"prefixLength\":124,\"publicIPAddressVersion\":\"IPv6\"").statusCode(201)
            .body("properties.ipPrefix", matchesPattern("2001:db8:[0-9a-f:]+::/124"));
        get("publicIPPrefixes").body("value.name", containsInAnyOrder("px1", "px6"));
    }

    @Test
    void aPrefixRefusesOtherLengthsAndTheBasicSku() {
        for (String[] bad : new String[][] {{"", "0"}, {"\"prefixLength\":27", "27"}, {"\"prefixLength\":32", "32"}}) {
            refused(prefix("px", "Standard", bad[0]), 400, "SpecifiedPrefixLengthNotSupported", "Specified "
                + "PrefixLength "
                + bad[1] + " for PublicIpPrefix " + id("publicIPPrefixes/px") + " is outside limits. Minimum "
                + "PrefixLength 28 Maximum PrefixLength 31.");
        }
        prefix("px", "Standard", "\"prefixLength\":\"x\"").statusCode(400)
            .body("error.code", equalTo("InvalidRequestFormat"));
        refused(prefix("px", "Basic", "\"prefixLength\":31"), 400, "PublicIpPrefixFeatureBasicSkuNotAllowed",
            "Basic sku is not supported for Public IP Prefix " + id("publicIPPrefixes/px") + ".");
    }

    // ── Subnets ──

    @Test
    void aGatewayListsTheSubnetsThatUseIt() {
        gateway("g1", "Standard", "").statusCode(201);
        gateway("g2", "Standard", "").statusCode(201);
        vnet("v1");
        subnet("v1", "a", id("natGateways/G1")).statusCode(200)
            .body("properties.natGateway.id", equalTo(id("natGateways/G1")));
        subnet("v1", "b", id("natGateways/g1")).statusCode(200);

        get("natGateways/g1").body("properties.subnets.id",
            contains(id("virtualNetworks/v1/subnets/a"), id("virtualNetworks/v1/subnets/b")));
        get("natGateways").body("value.find { it.name == 'g1' }.properties.subnets.size()", equalTo(2));
        get("virtualNetworks/v1").body("properties.subnets[0].properties.natGateway.id", equalTo(id("natGateways/G1")));
        // A PUT that leaves the subnets out keeps them, since they belong to the subnet.
        gateway("g1", "Standard", "\"idleTimeoutInMinutes\":10").statusCode(200)
            .body("properties.subnets.size()", equalTo(2));
        refused(delete("natGateways/g1"), 400, "CannotDeleteNatGatewayAssociatedToSubnet", "NAT Gateway "
            + id("natGateways/g1") + " is still configured on 2 subnets. Remove NAT Gateway from all referenced "
            + "subnets "
            + "and then delete NAT Gateway.");

        subnet("v1", "a", id("natGateways/g2")).statusCode(200);
        get("natGateways/g2").body("properties.subnets.id", contains(id("virtualNetworks/v1/subnets/a")));
        put("virtualNetworks/v1/subnets/b", "{\"properties\":{\"addressPrefix\":\"10.1.1.0/24\",\"natGateway\":null}}")
            .statusCode(200).body("properties", not(equalTo(null)));
        get("virtualNetworks/v1/subnets/b").body("properties.containsKey('natGateway')", equalTo(false));
        get("natGateways/g1").body("properties.subnets", nullValue());
        delete("natGateways/g1").statusCode(200);

        delete("virtualNetworks/v1/subnets/a").statusCode(200);
        get("natGateways/g2").body("properties.subnets", nullValue());
        subnet("v1", "a", id("natGateways/g2")).statusCode(200);
        delete("virtualNetworks/v1").statusCode(200);
        delete("natGateways/g2").statusCode(200);
    }

    @Test
    void aVnetPutSetsTheGatewayOfItsInlineSubnets() {
        gateway("g1", "Standard", "").statusCode(201);
        String vnet = "{\"location\":\"eastus2\",\"properties\":"
            + "{\"addressSpace\":{\"addressPrefixes\":[\"10.1.0.0/16\"]},"
            + "\"subnets\":[{\"name\":\"a\",\"properties\":{\"addressPrefix\":\"10.1.1.0/24\"%s}},"
            + "{\"name\":\"b\",\"properties\":{\"addressPrefix\":\"10.1.2.0/24\"%s}}]}}";
        String attach = ",\"natGateway\":{\"id\":\"" + id("natGateways/%s") + "\"}";
        put("virtualNetworks/v1", vnet.formatted("", attach.formatted("g1"))).statusCode(200);
        get("natGateways/g1").body("properties.subnets.id", contains(id("virtualNetworks/v1/subnets/b")));

        String gone = shouted("natGateways", "NONE");
        put("virtualNetworks/v1", vnet.formatted(attach.formatted("none"), "")).statusCode(400)
            .body("error.code", equalTo("InvalidResourceReference"))
            .body("error.message", equalTo("Resource " + gone + " referenced by resource " + id("virtualNetworks/v1")
                + " was not found. Please make sure that the referenced resource exists, and that both resources are "
                + "in "
                + "the same region."))
            .body("error.details[0].code", equalTo("NotFound"))
            .body("error.details[0].message", equalTo("Resource " + gone + " not found."));
        get("natGateways/g1").body("properties.subnets.id", contains(id("virtualNetworks/v1/subnets/b")));

        put("virtualNetworks/v1", vnet.formatted(",\"natGateway\":null", "")).statusCode(200)
            .body("properties.subnets[0].properties.containsKey('natGateway')", equalTo(false));
        get("natGateways/g1").body("properties.subnets", nullValue());
    }

    @Test
    void aSubnetRefusesAGatewayItCannotUse() {
        gateway("g1", "Standard", "").statusCode(201);
        vnet("v1");
        vnet("v2");
        refused(subnet("v1", "a", id("natGateways/none")), 404, "NotFound",
            "Resource " + id("natGateways/none") + " not found.");
        for (String bad : List.of("nope", id("publicIPAddresses/ip1"))) {
            refused(subnet("v1", "a", bad), 400, "LinkedInvalidPropertyId", "Property id '" + bad + "' at path "
                + "'properties.natGateway.id' is invalid. Expect fully qualified resource Id that start with "
                + "'/subscriptions/{subscriptionId}' or '/providers/{resourceProviderNamespace}/'.");
        }
        refused(subnet("v1", "GatewaySubnet", id("natGateways/g1")), 400, "NatGatewayCannotBeAttachedToGatewaySubnet",
            "NAT Gateway " + id("natGateways/g1") + " cannot be attached to gateway subnet "
                + id("virtualNetworks/v1/subnets/GatewaySubnet") + ". Attach NAT Gateway resource to a subnet which is "
                + "not a gateway subnet.");
        get("virtualNetworks/v1/subnets").body("value", empty());

        subnet("v1", "a", id("natGateways/g1")).statusCode(200);
        refused(subnet("v2", "a", id("natGateways/g1")), 400,
            "PublicNGWCannotBeUsedBySubnetsBelongingToDifferentVirtualNetworks", "Public NAT Gateway cannot be "
                + "configured on multiple virtual networks. NAT Gateway " + id("natGateways/g1") + " is currently "
                + "used on "
                + "virtual network " + shouted("virtualNetworks", "V2") + " and cannot be added to virtual network "
                + shouted("virtualNetworks", "V1") + ".");
    }

    @Test
    void anAssociationAcrossSubscriptionsIsSeenOnBothSides() {
        String other = "/subscriptions/sub-nat-2/resourceGroups/rg-nat/providers/Microsoft.Network/";
        publicIp("ip1", "StandardV2", "IPv4");
        String far = "{\"location\":\"eastus2\",\"sku\":{\"name\":\"%s\"},\"properties\":{\"publicIpAddresses\":"
            + refs("publicIPAddresses/ip1") + "}}";
        refused(given().contentType("application/json").body(far.formatted("Standard"))
                .when().put(other + "natGateways/far" + API).then(), 400, "NonStandardV2NatGatewayNotSupported",
            "Feature is not supported for a non StandardV2 NAT Gateway. " + other + "natGateways/far");
        given().contentType("application/json").body(far.formatted("StandardV2"))
            .when().put(other + "natGateways/far" + API).then().statusCode(201);
        get("publicIPAddresses/ip1").body("properties.natGateway.id", equalTo(other + "natGateways/far"));
        delete("publicIPAddresses/ip1").statusCode(400)
            .body("error.code", equalTo("PublicIPAddressCannotBeDeleted"));

        vnet("v1");
        subnet("v1", "a", other + "natGateways/far").statusCode(200);
        given().when().get(other + "natGateways/far" + API).then()
            .body("properties.subnets.id", contains(id("virtualNetworks/v1/subnets/a")));
        given().when().delete(other + "natGateways/far" + API).then().statusCode(400)
            .body("error.code", equalTo("CannotDeleteNatGatewayAssociatedToSubnet"));
    }

    @Test
    void aPublicIpKeepsItsSkuAndVersion() {
        publicIp("ip1", "Standard", "IPv4");
        publicIp("free", "Standard", "IPv4");
        publicIp("ipv2", "StandardV2", "IPv4");
        publicIp("ip6", "Standard", "IPv6");
        gateway("g1", "Standard", "\"publicIpAddresses\":" + refs("publicIPAddresses/ip1")).statusCode(201);
        String body = "{\"location\":\"eastus2\",\"sku\":{\"name\":\"%s\"},\"properties\":"
            + "{\"publicIPAllocationMethod\":\"Static\",\"publicIPAddressVersion\":\"%s\"}}";
        String withoutSku = "{\"location\":\"eastus2\",\"properties\":{}}";

        for (String name : List.of("ip1", "free")) {
            String id = id("publicIPAddresses/" + name);
            refused(put("publicIPAddresses/" + name.toUpperCase(Locale.ROOT), body.formatted("StandardV2", "IPv4")),
                400, "PublicIPSkuCannotUpgradeFromStandardToStandardV2", "PublicIp " + id + " cannot upgrade from "
                    + "standard SKU to standardV2 SKU in this region. Please use standard SKU publicIp.");
            refused(put("publicIPAddresses/" + name, withoutSku), 400, "PublicIPSKUCannotDowngradeUnlessUpgraded",
                "PublicIP " + id + " SKU cannot downgrade unless SKU has upgraded from Basic to Standard before.");
            refused(put("publicIPAddresses/" + name, body.formatted("Standard", "IPv6")), 400,
                "CannotChangePublicIpAddressVersionForExistingPublicIp", "Cannot change publicIpAddressVersion from "
                    + "'IPv4' to 'IPv6' for the existing PublicIp '" + id + "'.");
            put("publicIPAddresses/" + name, body.formatted("standard", "IPv4")).statusCode(200);
        }
        put("publicIPAddresses/ipv2", body.formatted("Standard", "IPv4")).statusCode(400)
            .body("error.code", equalTo("PublicIPSKUCannotDowngradeUnlessUpgraded"));
        put("publicIPAddresses/ip6", body.formatted("Standard", "IPv4")).statusCode(400)
            .body("error.message", containsString("from 'IPv6' to 'IPv4'"));
        get("publicIPAddresses/ipv2").body("sku.name", equalTo("StandardV2"));

        put("publicIPAddresses/basic", withoutSku).statusCode(200);
        put("publicIPAddresses/basic", body.formatted("Basic", "IPv4")).statusCode(200);
        for (String name : List.of("basic", "typo")) {
            put("publicIPAddresses/" + name, body.formatted("Standrad", "IPv4")).statusCode(400)
                .body("error.code", equalTo("InvalidRequestFormat"))
                .body("error.details[0].code", equalTo("InvalidJson"));
        }
        get("publicIPAddresses/typo").statusCode(404);
        put("publicIPAddresses/basic", body.formatted("Standard", "IPv4")).statusCode(200)
            .body("sku.name", equalTo("Standard"));
    }

    @Test
    void aPrefixKeepsItsSku() {
        prefix("px1", "Standard", "\"prefixLength\":31").statusCode(201);
        prefix("pxv2", "StandardV2", "\"prefixLength\":31").statusCode(201);
        for (String name : List.of("px1", "pxv2", "new")) {
            refused(put("publicIPPrefixes/" + name,
                    "{\"location\":\"eastus2\",\"properties\":{\"prefixLength\":31}}"),
                400, "PublicIpPrefixFeatureBasicSkuNotAllowed", "Basic sku is not supported for Public IP Prefix "
                    + id("publicIPPrefixes/" + name) + ".");
        }
        refused(prefix("px1", "StandardV2", "\"prefixLength\":31"), 400,
            "PublicIPPrefixSkuCannotUpgradeFromStandardToStandardV2", "PublicIpPrefix " + id("publicIPPrefixes/px1")
                + " cannot upgrade from standard SKU to standardV2 SKU in this region. Please use standard SKU "
                + "publicIpPrefix.");
        refused(prefix("pxv2", "Standard", "\"prefixLength\":31"), 400, "ExistingPublicIpPrefixCannotBeModified",
            "Cannot modify existing PublicIpPrefix " + id("publicIPPrefixes/pxv2") + ".");
        get("publicIPPrefixes/pxv2").body("sku.name", equalTo("StandardV2"));
        prefix("pxv2", "StandardV2", "\"prefixLength\":31").statusCode(200);
    }

    @Test
    void anObjectIsNoAddressListAndATextIsIgnored() {
        for (String list : List.of("publicIpAddresses", "publicIpPrefixes", "publicIpAddressesV6",
            "publicIpPrefixesV6")) {
            gateway("g1", "Standard", "\"" + list + "\":{\"id\":\"" + id("publicIPAddresses/ip1") + "\"}")
                .statusCode(400).body("error.code", equalTo("InvalidRequestFormat"))
                .body("error.details[0].code", equalTo("InvalidJson"))
                .body("error.details[0].message", containsString("Path 'properties." + list + "'."));
            gateway("g1", "Standard", "\"" + list + "\":[\"x\"]").statusCode(400)
                .body("error.code", equalTo("InvalidRequestFormat"))
                .body("error.details[0].code", equalTo("MissingJsonReferenceId"))
                .body("error.details[0].message", equalTo("Value for reference id is missing. Path properties."
                    + list + "[0]."));
        }
        get("natGateways/g1").statusCode(404);
        gateway("g1", "Standard", "\"publicIpAddresses\":\"x\"").statusCode(201)
            .body("properties", not(hasKey("publicIpAddresses")));
        gateway("g1", "Standard", "\"publicIpAddresses\":null").statusCode(200);

        publicIp("ip1", "Standard", "IPv4");
        gateway("g1", "Standard", "\"publicIpAddresses\":" + refs("publicIPAddresses/ip1")).statusCode(200);
        for (String bad : List.of("5", "true")) {
            gateway("g1", "Standard", "\"publicIpAddresses\":" + bad).statusCode(400)
                .body("error.details[0].code", equalTo("InvalidJson"));
        }
        get("publicIPAddresses/ip1").body("properties.natGateway.id", equalTo(id("natGateways/g1")));
    }

    @Test
    void aGatewayTakesSixteenAddressesOfEachVersion() {
        publicIp("ip1", "Standard", "IPv4");
        prefix("px28", "Standard", "\"prefixLength\":28").statusCode(201);
        prefix("px31", "Standard", "\"prefixLength\":31").statusCode(201);
        String limit = "NAT Gateway can support a maximum of 16 %1$s IP addresses.  NAT Gateway "
            + id("natGateways/%2$s") + " references %3$s %1$s Public IP addresses and %4$s addresses from %1$s Public IP "
            + "Prefixes (Total=%5$s).";
        String code4 = "ReachedLimitforIPv4PublicIpAddressAndIPv4PublicIpPrefixForNatGateway";
        refused(gateway("g1", "Standard", "\"publicIpPrefixes\":" + refs("publicIPPrefixes/px28")
            + ",\"publicIpAddresses\":" + refs("publicIPAddresses/ip1")), 400, code4,
            limit.formatted("IPv4", "g1", 1, 16, 17));
        refused(gateway("g1", "Standard", "\"publicIpPrefixes\":" + refs("publicIPPrefixes/px28",
            "publicIPPrefixes/px31")), 400, code4, limit.formatted("IPv4", "g1", 0, 18, 18));
        get("natGateways/g1").statusCode(404);

        String[] single = new String[17];
        for (int i = 0; i < single.length; i++) {
            publicIp("m" + i, "Standard", "IPv4");
            single[i] = "publicIPAddresses/m" + i;
        }
        refused(gateway("g1", "Standard", "\"publicIpAddresses\":" + refs(single)), 400, code4,
            limit.formatted("IPv4", "g1", 17, 0, 17));
        gateway("g1", "Standard", "\"publicIpAddresses\":" + refs(Arrays.copyOf(single, 16))).statusCode(201);

        publicIp("ip6v2", "StandardV2", "IPv6");
        prefix("pxv2", "StandardV2", "\"prefixLength\":28").statusCode(201);
        prefix("px6v2", "StandardV2", "\"prefixLength\":124,\"publicIPAddressVersion\":\"IPv6\"").statusCode(201);
        String both = "\"publicIpPrefixes\":" + refs("publicIPPrefixes/pxv2") + ",\"publicIpPrefixesV6\":"
            + refs("publicIPPrefixes/px6v2");
        gateway("gv", "StandardV2", both).statusCode(201);
        refused(gateway("gv", "StandardV2", both + ",\"publicIpAddressesV6\":" + refs("publicIPAddresses/ip6v2")),
            400, "ReachedLimitforIPv6PublicIpAddressAndIPv6PublicIpPrefixForNatGateway",
            limit.formatted("IPv6", "gv", 1, 16, 17));
    }

    @Test
    void aStandardV2GatewayKeepsTheIpVersionsInTheirOwnLists() {
        publicIp("ipv2", "StandardV2", "IPv4");
        publicIp("ip6v2", "StandardV2", "IPv6");
        refused(gateway("gv", "StandardV2", "\"publicIpAddressesV6\":" + refs("publicIPAddresses/ipv2")), 400,
            "IncorrectConfigurationForIPv4AddressesOrPrefixes", "IPv4 addresses should be set in PublicIpAddresses and "
                + "IPv4 prefixes in PublicIpPrefixes.");
        refused(gateway("gv", "StandardV2", "\"publicIpAddresses\":" + refs("publicIPAddresses/ip6v2")), 400,
            "IncorrectConfigurationForIPv6AddressesOrPrefixes", "IPv6 addresses should be set in PublicIpAddressesV6 "
                + "and IPv6 prefixes in PublicIpPrefixesV6 in standardV2 NAT Gateway.");
    }

    @Test
    void aBasicPublicIpIsRefused() {
        publicIp("basic", "basic", "IPv4");
        put("publicIPAddresses/no-sku", "{\"location\":\"eastus2\",\"properties\":{}}").statusCode(200);
        for (String sku : List.of("Standard", "StandardV2")) {
            for (String name : List.of("basic", "no-sku")) {
                gateway("g1", sku, "\"publicIpAddresses\":" + refs("publicIPAddresses/" + name)).statusCode(400)
                    .body("error.code", equalTo("NatGatewayCannotUseBasicSkuPublicIPAddress"));
            }
        }
        get("natGateways/g1").statusCode(404);
    }

    @Test
    void aSlashAtTheEndOfAReferenceIsDroppedAndEqualReferencesAreOne() {
        publicIp("ip1", "Standard", "IPv4");
        gateway("g1", "Standard", "\"publicIpAddresses\":" + refs("publicIPAddresses/ip1/", "publicIPAddresses/IP1"))
            .statusCode(201).body("properties.publicIpAddresses.id", contains(id("publicIPAddresses/ip1")));
        get("publicIPAddresses/ip1").body("properties.natGateway.id", equalTo(id("natGateways/g1")));
        delete("publicIPAddresses/ip1").statusCode(400)
            .body("error.code", equalTo("PublicIPAddressCannotBeDeleted"));
        gateway("g2", "Standard", "\"publicIpAddresses\":" + refs("publicIPAddresses/ip1")).statusCode(400)
            .body("error.code", equalTo("PublicIPAddressInUse"));

        vnet("v1");
        subnet("v1", "a", id("natGateways/g1/")).statusCode(200)
            .body("properties.natGateway.id", equalTo(id("natGateways/g1")));
        get("natGateways/g1").body("properties.subnets.id", contains(id("virtualNetworks/v1/subnets/a")));
        put("virtualNetworks/v2", "{\"location\":\"eastus2\",\"properties\":{\"addressSpace\":{\"addressPrefixes\":"
            + "[\"10.2.0.0/16\"]},\"subnets\":[]}}").statusCode(200);
        gateway("g2", "Standard", "").statusCode(201);
        put("virtualNetworks/v2", "{\"location\":\"eastus2\",\"properties\":{\"addressSpace\":{\"addressPrefixes\":"
            + "[\"10.2.0.0/16\"]},\"subnets\":[{\"name\":\"b\",\"properties\":{\"addressPrefix\":\"10.2.1.0/24\","
            + "\"natGateway\":{\"id\":\"" + id("natGateways/g2/") + "\"}}}]}}").statusCode(200)
            .body("properties.subnets[0].properties.natGateway.id", equalTo(id("natGateways/g2")));
        delete("natGateways/g2").statusCode(400)
            .body("error.code", equalTo("CannotDeleteNatGatewayAssociatedToSubnet"));
    }

    @Test
    void twoGatewaysCannotTakeOnePublicIpAtTheSameTime() throws Exception {
        publicIp("ip1", "Standard", "IPv4");
        assertEquals(400, whileAGatewayTakesIp1(() -> putGateway("second", mock(HttpHeaders.class))));
        get("natGateways").body("value.name", contains("first"));
    }

    @Test
    void aPublicIpCannotBeDeletedWhileAGatewayTakesIt() throws Exception {
        publicIp("ip1", "Standard", "IPv4");
        assertEquals(400, whileAGatewayTakesIp1(() -> send("DELETE", "publicIPAddresses/ip1",
            mock(HttpHeaders.class), "")));
        get("publicIPAddresses/ip1").statusCode(200);
    }

    /** Holds the PUT of a gateway between its checks and its write, and runs {@code other}, whose status it returns. */
    private int whileAGatewayTakesIp1(Supplier<Integer> other) throws Exception {
        CountDownLatch checked = new CountDownLatch(1);
        CountDownLatch otherDone = new CountDownLatch(1);
        HttpHeaders held = mock(HttpHeaders.class);
        when(held.getHeaderString("If-Match")).thenAnswer(call -> {
            checked.countDown();
            otherDone.await(1, TimeUnit.SECONDS);
            return null;
        });
        CompletableFuture<Integer> first = CompletableFuture.supplyAsync(() -> putGateway("first", held));
        assertTrue(checked.await(20, TimeUnit.SECONDS));
        CompletableFuture<Integer> second = CompletableFuture.supplyAsync(other)
            .whenComplete((status, error) -> otherDone.countDown());
        assertEquals(201, first.get(20, TimeUnit.SECONDS));
        return second.get(20, TimeUnit.SECONDS);
    }

    private int putGateway(String name, HttpHeaders headers) {
        return send("PUT", "natGateways/" + name, headers, "{\"location\":\"eastus2\",\"sku\":{\"name\":\"Standard\"},"
            + "\"properties\":{\"publicIpAddresses\":" + refs("publicIPAddresses/ip1") + "}}");
    }

    private int send(String method, String resource, HttpHeaders headers, String body) {
        String path = BASE.substring(1) + resource;
        AzureRequest request = new AzureRequest(method, "arm", "arm", path, headers,
            new ByteArrayInputStream(body.getBytes(StandardCharsets.UTF_8)), Map.of(), null, false);
        try (Response response = service.handleArm(request, path, method, "sub-nat")) {
            return response.getStatus();
        }
    }
}
