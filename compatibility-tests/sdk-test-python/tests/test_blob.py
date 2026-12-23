import os
import pytest
import requests
import uuid
from azure.core import MatchConditions
from azure.core.exceptions import HttpResponseError, ResourceNotFoundError, ResourceExistsError
from azure.storage.blob import BlobAnalyticsLogging, CorsRule, RetentionPolicy
from azure.storage.blob._shared.authentication import StorageHttpChallenge

ACCOUNT_NAME = "devstoreaccount1"
EMULATOR_BASE = os.environ.get("FLOCI_AZ_ENDPOINT", "http://localhost:4577")


def make_container_name():
    return f"test-{uuid.uuid4().hex[:12]}"


# --- Golden path ---

def test_container_lifecycle(blob_service_client):
    name = make_container_name()

    blob_service_client.create_container(name)

    containers = [c.name for c in blob_service_client.list_containers()]
    assert name in containers

    blob_service_client.delete_container(name)

    containers = [c.name for c in blob_service_client.list_containers()]
    assert name not in containers


def test_blob_lifecycle(blob_service_client):
    container_name = make_container_name()
    blob_name = "hello.txt"
    content = b"Hello from Azure SDK Python!"

    blob_service_client.create_container(container_name)
    container = blob_service_client.get_container_client(container_name)

    blob = container.get_blob_client(blob_name)
    blob.upload_blob(content, blob_type="BlockBlob", overwrite=True)

    downloaded = blob.download_blob().readall()
    assert downloaded == content

    blobs = list(container.list_blobs())
    assert len(blobs) == 1
    assert blobs[0].name == blob_name

    blob.delete_blob()
    assert list(container.list_blobs()) == []

    blob_service_client.delete_container(container_name)


def test_multiple_blobs(blob_service_client):
    container_name = make_container_name()
    blob_service_client.create_container(container_name)
    container = blob_service_client.get_container_client(container_name)

    names = [f"file-{i}.txt" for i in range(5)]
    for name in names:
        container.get_blob_client(name).upload_blob(b"data", overwrite=True)

    blobs = [b.name for b in container.list_blobs()]
    assert sorted(blobs) == sorted(names)

    blob_service_client.delete_container(container_name)


# --- Error cases ---

def test_blob_not_found(blob_service_client):
    container_name = make_container_name()
    blob_service_client.create_container(container_name)
    container = blob_service_client.get_container_client(container_name)

    blob = container.get_blob_client("does-not-exist.txt")
    with pytest.raises(ResourceNotFoundError) as exc_info:
        blob.download_blob().readall()
    assert exc_info.value.error_code == "BlobNotFound"

    blob_service_client.delete_container(container_name)


def test_container_already_exists(blob_service_client):
    name = make_container_name()
    blob_service_client.create_container(name)

    with pytest.raises(ResourceExistsError) as exc_info:
        blob_service_client.create_container(name)
    assert exc_info.value.error_code == "ContainerAlreadyExists"

    blob_service_client.delete_container(name)


def test_blob_overwrite(blob_service_client):
    container_name = make_container_name()
    blob_service_client.create_container(container_name)
    container = blob_service_client.get_container_client(container_name)

    blob = container.get_blob_client("overwrite.txt")
    blob.upload_blob(b"original", overwrite=True)
    blob.upload_blob(b"updated", overwrite=True)

    assert blob.download_blob().readall() == b"updated"

    blob_service_client.delete_container(container_name)


def test_blob_metadata_round_trip(blob_service_client):
    container_name = make_container_name()
    blob_service_client.create_container(container_name)
    container = blob_service_client.get_container_client(container_name)
    blob = container.get_blob_client("metadata.txt")

    blob.upload_blob(b"metadata", metadata={"owner": "compat"}, overwrite=True)
    assert blob.get_blob_properties().metadata == {"owner": "compat"}

    blob.set_blob_metadata({"owner": "updated", "purpose": "blob-parity"})
    assert blob.get_blob_properties().metadata == {"owner": "updated", "purpose": "blob-parity"}

    listed = list(container.list_blobs(include=["metadata"]))
    assert len(listed) == 1
    assert listed[0].metadata == {"owner": "updated", "purpose": "blob-parity"}

    blob_service_client.delete_container(container_name)


def test_container_metadata_round_trip(blob_service_client):
    container_name = make_container_name()
    container = blob_service_client.create_container(container_name, metadata={"owner": "compat"})
    try:
        assert container.get_container_properties().metadata == {"owner": "compat"}

        container.set_container_metadata({"owner": "updated", "purpose": "container-parity"})
        assert container.get_container_properties().metadata == {"owner": "updated", "purpose": "container-parity"}

        listed = list(blob_service_client.list_containers(name_starts_with=container_name, include_metadata=True))
        assert len(listed) == 1
        assert listed[0].metadata == {"owner": "updated", "purpose": "container-parity"}

        container.set_container_metadata({})
        assert container.get_container_properties().metadata == {}
    finally:
        blob_service_client.delete_container(container_name)


def test_blob_range_download(blob_service_client):
    container_name = make_container_name()
    blob_service_client.create_container(container_name)
    container = blob_service_client.get_container_client(container_name)
    blob = container.get_blob_client("range.txt")

    blob.upload_blob(b"0123456789", overwrite=True)

    assert blob.download_blob(offset=2, length=4).readall() == b"2345"

    blob_service_client.delete_container(container_name)


def test_blob_conditional_download_rejects_wrong_etag(blob_service_client):
    container_name = make_container_name()
    blob_service_client.create_container(container_name)
    container = blob_service_client.get_container_client(container_name)
    blob = container.get_blob_client("conditional.txt")

    blob.upload_blob(b"condition", overwrite=True)
    etag = blob.get_blob_properties().etag

    assert blob.download_blob(etag=etag, match_condition=MatchConditions.IfNotModified).readall() == b"condition"

    with pytest.raises(HttpResponseError) as exc_info:
        blob.download_blob(etag="wrong-etag", match_condition=MatchConditions.IfNotModified).readall()
    assert exc_info.value.status_code == 412

    blob_service_client.delete_container(container_name)


# --- Large payload tests (regression for Jackson StreamConstraintsException > 20 MB) ---

def test_large_blob_single_put(blob_service_client):
    """25 MB blob via PutBlob — just above the old 20 MB Jackson string-length default."""
    container_name = make_container_name()
    blob_service_client.create_container(container_name)
    container = blob_service_client.get_container_client(container_name)

    size = 25 * 1024 * 1024  # 25 MB
    data = b"x" * size

    blob = container.get_blob_client("large-single.bin")
    blob.upload_blob(data, overwrite=True, max_concurrency=1)

    props = blob.get_blob_properties()
    assert props.size == size

    blob_service_client.delete_container(container_name)


def test_large_blob_block_upload(blob_service_client):
    """100 MB blob — SDK switches to Put Block / Put Block List chunked upload."""
    container_name = make_container_name()
    blob_service_client.create_container(container_name)
    container = blob_service_client.get_container_client(container_name)

    size = 100 * 1024 * 1024  # 100 MB
    data = b"y" * size

    blob = container.get_blob_client("large-chunked.bin")
    blob.upload_blob(data, overwrite=True)

    props = blob.get_blob_properties()
    assert props.size == size

    blob_service_client.delete_container(container_name)


@pytest.mark.strict_storage_access
def test_refused_anonymous_request_carries_a_parsable_challenge(blob_service_client):
    name = make_container_name()
    blob_service_client.create_container(name)
    try:
        response = requests.get(
            f"{EMULATOR_BASE}/{ACCOUNT_NAME}/{name}?restype=container",
            headers={"x-ms-version": "2025-01-05"},
            timeout=30,
        )
        if 200 <= response.status_code < 300:
            pytest.skip("strict-storage-access is off")

        assert response.status_code == 401
        assert "WWW-Authenticate" in response.headers
        challenge = StorageHttpChallenge(response.headers["WWW-Authenticate"])

        assert challenge.tenant_id == "00000000-0000-0000-0000-000000000002"
        assert challenge.resource_id == "https://storage.azure.com"
    finally:
        blob_service_client.delete_container(name)


def test_service_cors_rules_round_trip(blob_service_client):
    rule = CorsRule(
        ["http://app.test"],
        ["GET", "PUT"],
        allowed_headers=["x-ms-*"],
        exposed_headers=["x-ms-meta-*"],
        max_age_in_seconds=500,
    )
    try:
        blob_service_client.set_service_properties(cors=[rule])

        rules = blob_service_client.get_service_properties()["cors"]
        assert len(rules) == 1
        assert rules[0].allowed_origins == "http://app.test"
        assert rules[0].allowed_methods == "GET,PUT"
        assert rules[0].max_age_in_seconds == 500

        # Every argument left at None is left out of the request, so this Set has no <Cors>.
        blob_service_client.set_service_properties(
            analytics_logging=BlobAnalyticsLogging(
                read=False, write=False, delete=False,
                retention_policy=RetentionPolicy(enabled=False),
            )
        )
        assert len(blob_service_client.get_service_properties()["cors"]) == 1

        blob_service_client.set_service_properties(cors=[])
        assert blob_service_client.get_service_properties()["cors"] == []
    finally:
        blob_service_client.set_service_properties(cors=[])


def test_list_blobs_with_snapshots(blob_service_client):
    container_name = make_container_name()
    blob_service_client.create_container(container_name)
    container = blob_service_client.get_container_client(container_name)
    blob = container.get_blob_client("doc.txt")

    blob.upload_blob(b"v1", metadata={"version": "1"}, overwrite=True)
    snap1 = blob.create_snapshot()["snapshot"]

    blob.upload_blob(b"v2-longer", metadata={"version": "2"}, overwrite=True)
    snap2 = blob.create_snapshot()["snapshot"]

    blob.upload_blob(b"v3", metadata={"version": "3"}, overwrite=True)

    listed = list(container.list_blobs(include=["snapshots", "metadata"]))
    assert len(listed) == 3
    assert listed[0].snapshot == snap1
    assert listed[0].metadata == {"version": "1"}
    assert listed[1].snapshot == snap2
    assert listed[1].metadata == {"version": "2"}
    assert listed[2].snapshot is None
    assert listed[2].metadata == {"version": "3"}

    blob_service_client.delete_container(container_name)
