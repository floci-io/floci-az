"""NAT gateway compatibility test, through the ``azure-mgmt-network`` SDK.

Creates a public IP, a public IP prefix and a virtual network, puts a NAT gateway
in front of a subnet, and checks that the SDK's models carry each association on
both sides, that what is in use cannot be deleted, and that Azure's refusals reach
the caller as the SDK's errors.
"""
import os
import time

import pytest
import requests
from azure.core.credentials import AccessToken, TokenCredential
from azure.core.exceptions import HttpResponseError, ResourceNotFoundError
from azure.core.pipeline.policies import SansIOHTTPPolicy
from azure.mgmt.network import NetworkManagementClient

EMULATOR_BASE = os.environ.get("FLOCI_AZ_ENDPOINT", "http://localhost:4577")
SUB = os.environ.get("FLOCI_AZ_SUBSCRIPTION", "00000000-0000-0000-0000-000000000001")
RG = "sdk-test-rg-nat"
RG_URL = f"{EMULATOR_BASE}/subscriptions/{SUB}/resourceGroups/{RG}?api-version=2021-04-01"
HEADERS = {"Authorization": "Bearer fake"}
LOCATION = "eastus2"


class FakeCredential(TokenCredential):
    """Returns a static fake Bearer token: no Entra sign-in is needed for the local emulator."""

    def get_token(self, *scopes, **kwargs):
        return AccessToken("fake-token-for-local-emulator", int(time.time()) + 3600)


class StaticBearerPolicy(SansIOHTTPPolicy):
    """Stands in for the SDK's bearer policy, which refuses to send a token over plain HTTP."""

    def on_request(self, request):
        request.http_request.headers["Authorization"] = "Bearer fake-token-for-local-emulator"


@pytest.fixture(scope="module")
def network():
    put = requests.put(RG_URL, json={"location": LOCATION}, headers=HEADERS, timeout=10)
    assert put.status_code in (200, 201), put.text
    with NetworkManagementClient(FakeCredential(), SUB, base_url=EMULATOR_BASE, polling_interval=0,
                                 authentication_policy=StaticBearerPolicy()) as client:
        yield client
    requests.delete(RG_URL, headers=HEADERS, timeout=30)


def gateway_body(**properties):
    return {"location": LOCATION, "sku": {"name": "Standard"}, "properties": properties}


def test_associations_show_on_both_sides(network):
    address = network.public_ip_addresses.begin_create_or_update(
        RG, "ip1", {"location": LOCATION, "sku": {"name": "Standard"},
                    "properties": {"publicIPAllocationMethod": "Static"}}).result()
    prefix = network.public_ip_prefixes.begin_create_or_update(
        RG, "px1", {"location": LOCATION, "sku": {"name": "Standard"}, "properties": {"prefixLength": 31}}).result()
    assert prefix.ip_prefix.endswith("/31")
    gateway = network.nat_gateways.begin_create_or_update(RG, "gw", gateway_body(
        idleTimeoutInMinutes=10, publicIpAddresses=[{"id": address.id}], publicIpPrefixes=[{"id": prefix.id}])).result()
    assert gateway.provisioning_state == "Succeeded"
    assert gateway.sku.name == "Standard"
    network.virtual_networks.begin_create_or_update(RG, "vnet", {
        "location": LOCATION, "properties": {"addressSpace": {"addressPrefixes": ["10.1.0.0/16"]}}}).result()
    subnet = network.subnets.begin_create_or_update(RG, "vnet", "a", {
        "properties": {"addressPrefix": "10.1.1.0/24", "natGateway": {"id": gateway.id}}}).result()

    read = network.nat_gateways.get(RG, "gw")
    assert read.idle_timeout_in_minutes == 10
    assert [item.id for item in read.public_ip_addresses] == [address.id]
    assert [item.id for item in read.public_ip_prefixes] == [prefix.id]
    assert [item.id for item in read.subnets] == [subnet.id]
    assert network.public_ip_addresses.get(RG, "ip1").nat_gateway.id == gateway.id
    assert network.public_ip_prefixes.get(RG, "px1").nat_gateway.id == gateway.id
    assert network.subnets.get(RG, "vnet", "a").nat_gateway.id == gateway.id
    assert [item.name for item in network.nat_gateways.list(RG)] == ["gw"]
    assert network.nat_gateways.update_tags(RG, "gw", {"tags": {"env": "dev"}}).tags == {"env": "dev"}


def test_what_is_in_use_cannot_be_deleted(network):
    for delete, code in (
        (lambda: network.nat_gateways.begin_delete(RG, "gw"), "CannotDeleteNatGatewayAssociatedToSubnet"),
        (lambda: network.public_ip_addresses.begin_delete(RG, "ip1"), "PublicIPAddressCannotBeDeleted"),
        (lambda: network.public_ip_prefixes.begin_delete(RG, "px1"), "PublicIpPrefixInUseCannotBeDeleted"),
    ):
        with pytest.raises(HttpResponseError) as refused:
            delete().result()
        assert refused.value.status_code == 400
        assert refused.value.error.code == code


def test_a_refused_gateway_is_an_sdk_error(network):
    with pytest.raises(HttpResponseError) as refused:
        network.nat_gateways.begin_create_or_update(RG, "bad", gateway_body(idleTimeoutInMinutes=3)).result()
    assert refused.value.error.code == "NatGatewayIdleTimeoutIsOutOfRange"
    with pytest.raises(ResourceNotFoundError):
        network.nat_gateways.get(RG, "bad")


def test_deleting_the_subnet_frees_the_gateway_and_its_addresses(network):
    network.subnets.begin_delete(RG, "vnet", "a").result()
    assert not network.nat_gateways.get(RG, "gw").subnets
    network.nat_gateways.begin_delete(RG, "gw").result()
    assert network.public_ip_addresses.get(RG, "ip1").nat_gateway is None
    network.public_ip_addresses.begin_delete(RG, "ip1").result()
    network.public_ip_prefixes.begin_delete(RG, "px1").result()
    assert list(network.nat_gateways.list(RG)) == []
