"""Key Vault under parity-overrides.strict-keyvault-access: only a token the emulator's Entra
signed gets in. The sdk-test-python-strict leg turns the override on; elsewhere these skip."""
import re
import uuid

import pytest
from azure.core.exceptions import ClientAuthenticationError
from azure.identity import ClientSecretCredential
from azure.keyvault.secrets import SecretClient

from .conftest import ENDPOINT, VAULT_URL, FakeCredential, ForceHttpTransport

TENANT = "00000000-0000-0000-0000-000000000002"
CLIENT_ID = "11111111-1111-1111-1111-111111111111"
CLIENT_SECRET = "floci-az-dev-secret"
# The identity library only accepts an https authority; EntraTransport sends it over http.
AUTHORITY = re.sub(r"^http://", "https://", ENDPOINT)


class EntraTransport(ForceHttpTransport):
    """Sends Entra calls over plain http but tells the emulator the client used https, so the
    discovery document it returns names an https token endpoint, which MSAL requires."""
    def send(self, request, **kwargs):
        request.headers["X-Forwarded-Proto"] = "https"
        return super().send(request, **kwargs)


def secret_client(credential):
    return SecretClient(
        vault_url=VAULT_URL,
        credential=credential,
        transport=ForceHttpTransport(),
        verify_challenge_resource=False,
    )


def entra_credential():
    return ClientSecretCredential(
        tenant_id=TENANT,
        client_id=CLIENT_ID,
        client_secret=CLIENT_SECRET,
        authority=AUTHORITY,
        disable_instance_discovery=True,
        transport=EntraTransport(),
    )


def secret_name():
    return f"strict-{uuid.uuid4().hex[:12]}"


def skip_unless_fake_tokens_are_refused():
    client = secret_client(FakeCredential())
    name = secret_name()
    try:
        client.set_secret(name, "probe")
    except ClientAuthenticationError:
        return
    client.begin_delete_secret(name)
    pytest.skip("strict-keyvault-access is off")


@pytest.mark.strict_keyvault_access
def test_a_fake_token_is_refused():
    skip_unless_fake_tokens_are_refused()

    with pytest.raises(ClientAuthenticationError) as refused:
        secret_client(FakeCredential()).set_secret(secret_name(), "nope")

    assert refused.value.status_code == 401


@pytest.mark.strict_keyvault_access
def test_a_real_entra_token_sets_and_gets_a_secret():
    skip_unless_fake_tokens_are_refused()
    client = secret_client(entra_credential())
    name = secret_name()

    client.set_secret(name, "signed-by-entra")

    assert client.get_secret(name).value == "signed-by-entra"
    client.begin_delete_secret(name)
