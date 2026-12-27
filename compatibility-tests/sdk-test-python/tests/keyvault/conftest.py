import os
import re
import time
from urllib.parse import urlsplit
import pytest
from azure.core.credentials import AccessToken, TokenCredential
from azure.core.pipeline.transport import RequestsTransport
from azure.keyvault.secrets import SecretClient
from azure.keyvault.keys import KeyClient


class FakeCredential(TokenCredential):
    """Returns a static fake Bearer token — no AAD needed for the local emulator."""
    def get_token(self, *scopes, **kwargs):
        return AccessToken("fake-token-for-local-emulator", int(time.time()) + 3600)


class ForceHttpTransport(RequestsTransport):
    """Rewrites https:// → http:// so the SDK's TLS-enforcement check passes
    (it inspects the URL before the transport layer) while traffic actually
    goes to the plain-HTTP emulator. The URL is restored after sending: the
    challenge policy re-checks it on the 401 response (azure-keyvault 4.11.3+)
    and rejects a request left pointing at http://."""
    def send(self, request, **kwargs):
        original_url = request.url
        request.url = original_url.replace("https://", "http://", 1)
        try:
            return super().send(request, **kwargs)
        finally:
            request.url = original_url


class HostStyleTransport(ForceHttpTransport):
    """Sends a request for {vault}.vault.localhost to the emulator under that Host header, so the SDK
    sees a host that names its vault and nothing has to resolve it."""
    def send(self, request, **kwargs):
        original_url = request.url
        target = urlsplit(original_url)
        request.headers["Host"] = target.netloc
        request.url = target._replace(netloc=urlsplit(ENDPOINT).netloc).geturl()
        try:
            return super().send(request, **kwargs)
        finally:
            request.url = original_url


ENDPOINT = os.environ.get("FLOCI_AZ_ENDPOINT", "http://localhost:4577")
# The SDK requires an https:// vault URL; ForceHttpTransport converts it back to http://
VAULT_URL = re.sub(r"^http://", "https://", ENDPOINT) + "/devstoreaccount1-keyvault"


@pytest.fixture
def client():
    return SecretClient(
        vault_url=VAULT_URL,
        credential=FakeCredential(),
        transport=ForceHttpTransport(),
        verify_challenge_resource=False,
    )


@pytest.fixture
def host_style_client():
    """Leaves the challenge resource verification on, as an app that targets Azure does."""
    return SecretClient(
        vault_url="https://kv-local.vault.localhost:4577",
        credential=FakeCredential(),
        transport=HostStyleTransport(),
    )


@pytest.fixture
def keys_client():
    return KeyClient(
        vault_url=VAULT_URL,
        credential=FakeCredential(),
        transport=ForceHttpTransport(),
        verify_challenge_resource=False,
    )


@pytest.fixture
def hsm_keys_client():
    hsm_url = re.sub(r"^http://", "https://", ENDPOINT) + "/devstoreaccount1-managedhsm"
    return KeyClient(
        vault_url=hsm_url,
        credential=FakeCredential(),
        transport=ForceHttpTransport(),
        verify_challenge_resource=False,
    )
