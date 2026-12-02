"""IoT Hub device telemetry over MQTT with the Azure IoT device SDK (azure-iot-device).

The SDK builds the MQTT user name, the device SAS token and the telemetry topic with its property bag
itself, so these tests pin what floci-az's front door and broker accept from a real device client.

Needs a floci-az with FLOCI_AZ_TLS_ENABLED=true and FLOCI_AZ_SERVICES_IOTHUB_MQTT_ENABLED=true, and Docker
for the hub's broker. IOTHUB_MQTT_HOST names the host the front door listens on (port 8883): the SDK connects
to {hub}.azure-devices.net, which the tests resolve to that host, so SNI and the certificate check are the
ones a device sees.
"""
import base64
import hashlib
import hmac
import os
import socket
import time
import urllib.parse
import uuid

import paho.mqtt.client as mqtt
import pytest
import requests
from azure.iot.device import IoTHubDeviceClient, Message
from azure.iot.device.exceptions import ConnectionFailedError, CredentialError

BASE = os.environ.get("FLOCI_AZ_ENDPOINT", "http://localhost:4577")
SUB = os.environ.get("FLOCI_AZ_SUBSCRIPTION", "00000000-0000-0000-0000-000000000001")
MQTT_HOST = os.environ.get("IOTHUB_MQTT_HOST")
RG = "sdk-test-rg-iothub"
HUB = f"sdk-test-iothub-{uuid.uuid4().hex[:8]}"
HUB_HOST = f"{HUB}.azure-devices.net"
ARM_API = "2023-06-30"
SERVICE_API = "2021-04-12"
ARM_HEADERS = {"Authorization": "Bearer fake", "Content-Type": "application/json"}
# A hub's broker starts in the background after the hub's PUT, and its image may still be pulling.
BROKER_START_SECONDS = 120
BROKER_UNAVAILABLE = mqtt.connack_string(mqtt.CONNACK_REFUSED_SERVER_UNAVAILABLE)

pytestmark = pytest.mark.skipif(
    not MQTT_HOST,
    reason="needs IOTHUB_MQTT_HOST: a floci-az with FLOCI_AZ_SERVICES_IOTHUB_MQTT_ENABLED=true",
)


def arm(path):
    return f"{BASE}/subscriptions/{SUB}/resourceGroups/{RG}{path}"


def sas(resource, key, policy=None, ttl=3600):
    """A SAS token as the Azure IoT SDKs sign it; a device token names no policy."""
    uri = urllib.parse.quote(resource, safe="")
    expiry = int(time.time()) + ttl
    signature = hmac.new(base64.b64decode(key), f"{uri}\n{expiry}".encode(), hashlib.sha256).digest()
    token = f"SharedAccessSignature sr={uri}&sig={urllib.parse.quote(base64.b64encode(signature), safe='')}&se={expiry}"
    return token + (f"&skn={policy}" if policy else "")


@pytest.fixture(scope="module", autouse=True)
def hub_host_resolves_to_floci():
    """Resolves {hub}.azure-devices.net to the front door, as an /etc/hosts entry would."""
    original = socket.getaddrinfo
    target = socket.gethostbyname(MQTT_HOST)

    def resolve(host, *args, **kwargs):
        return original(target if host == HUB_HOST else host, *args, **kwargs)

    socket.getaddrinfo = resolve
    yield
    socket.getaddrinfo = original


@pytest.fixture(scope="module")
def owner_key():
    requests.put(f"{BASE}/subscriptions/{SUB}/resourcegroups/{RG}?api-version=2021-04-01",
                 json={"location": "westus2"}, headers=ARM_HEADERS, timeout=30).raise_for_status()
    hub = arm(f"/providers/Microsoft.Devices/IotHubs/{HUB}")
    body = {"location": "westus2", "sku": {"name": "S1", "capacity": 1}, "properties": {}}
    try:
        put = requests.put(f"{hub}?api-version={ARM_API}", json=body, headers=ARM_HEADERS, timeout=30)
        assert put.status_code in (200, 201), put.text
        keys = requests.post(f"{hub}/listkeys?api-version={ARM_API}", headers=ARM_HEADERS, timeout=30)
        assert keys.status_code == 200, keys.text
        yield next(k["primaryKey"] for k in keys.json()["value"] if k["keyName"] == "iothubowner")
    finally:
        # Deleting the hub removes its broker container.
        requests.delete(f"{hub}?api-version={ARM_API}", headers=ARM_HEADERS, timeout=30)


def register(owner_key, device_id):
    """Creates the device on the hub's service API and answers its primary key."""
    put = requests.put(
        f"{BASE}/devices/{device_id}?api-version={SERVICE_API}",
        json={"deviceId": device_id},
        headers={"Host": HUB_HOST, "Authorization": sas(HUB_HOST, owner_key, "iothubowner")},
        timeout=30,
    )
    assert put.status_code == 200, put.text
    return put.json()["authentication"]["symmetricKey"]["primaryKey"]


@pytest.fixture(scope="module")
def ca_pem():
    got = requests.get(f"{BASE}/_floci/tls-cert", timeout=10)
    assert got.status_code == 200 and "BEGIN CERTIFICATE" in got.text, (
        "floci-az does not publish its CA: set FLOCI_AZ_TLS_ENABLED=true on the emulator")
    return got.text


def device_client(device_id, key, ca_pem):
    return IoTHubDeviceClient.create_from_connection_string(
        f"HostName={HUB_HOST};DeviceId={device_id};SharedAccessKey={key}",
        server_verification_cert=ca_pem,
        connection_retry=False,
    )


def broker_starting(error):
    """Whether the front door refused the CONNECT because the hub's broker is not running yet (CONNACK 3)."""
    while error is not None:
        if BROKER_UNAVAILABLE in str(error):
            return True
        error = error.__cause__
    return False


def connect(client):
    """Connects, retrying while the hub's broker starts, as the SDKs' own retry would; any other failure is raised."""
    deadline = time.monotonic() + BROKER_START_SECONDS
    while True:
        try:
            client.connect()
            return
        except ConnectionFailedError as e:
            if not broker_starting(e) or time.monotonic() > deadline:
                raise
            time.sleep(2)


def test_a_device_sends_telemetry_with_its_property_bag(owner_key, ca_pem):
    key = register(owner_key, "sdk-device-1")
    client = device_client("sdk-device-1", key, ca_pem)
    try:
        connect(client)
        message = Message('{"temperature": 21.5}', content_encoding="utf-8", content_type="application/json")
        message.custom_properties["room"] = "lab 1"
        # Returns once the broker has acknowledged the QoS 1 PUBLISH; a topic or property bag the broker
        # refused would close the connection without a PUBACK and fail here instead.
        client.send_message(message)
        client.send_message("plain")
        assert client.connected
    finally:
        client.shutdown()


def test_a_token_signed_with_another_key_is_refused(owner_key, ca_pem):
    key = register(owner_key, "sdk-device-2")
    # Connects with the right key first, so the refusal below is the token's and not a broker still starting.
    valid = device_client("sdk-device-2", key, ca_pem)
    try:
        connect(valid)
    finally:
        valid.shutdown()

    wrong_key = base64.b64encode(os.urandom(32)).decode()
    client = device_client("sdk-device-2", wrong_key, ca_pem)
    try:
        with pytest.raises(CredentialError):
            client.connect()
    finally:
        client.shutdown()
