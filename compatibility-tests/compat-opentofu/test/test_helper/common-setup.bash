#!/usr/bin/env bash
# Common setup for floci-az OpenTofu bats tests

TOFU_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"

# Load bats helpers
if [[ -n "${BATS_LIB_PATH:-}" ]]; then
    load "${BATS_LIB_PATH}/bats-support/load"
    load "${BATS_LIB_PATH}/bats-assert/load"
else
    echo "Error: BATS_LIB_PATH not set" >&2
    exit 1
fi

export FLOCI_AZ_ENDPOINT="${FLOCI_AZ_ENDPOINT:-http://localhost:4577}"
export TF_VAR_subscription_id="${TF_VAR_subscription_id:-00000000-0000-0000-0000-000000000001}"
export TF_VAR_tenant_id="${TF_VAR_tenant_id:-00000000-0000-0000-0000-000000000002}"
# TF_VAR_metadata_host is set by run-bats-in-container.sh; default for local runs
export TF_VAR_metadata_host="${TF_VAR_metadata_host:-localhost:4577}"

# Resource names that match main.tf
export SA_NAME="flocitestsa"
export RG_NAME="floci-test-rg"
export KV_NAME="floci-test-kv"
export CONTAINER_NAME="floci-test-container"
export QUEUE_NAME="floci-test-queue"
export SECRET_NAME="floci-test-secret"
export VNET_NAME="floci-test-vnet"
export NIC_NAME="floci-test-nic"
export NAT_NAME="floci-test-nat"
export VM_NAME="floci-test-vm"
export REDIS_NAME="floci-test-redis"
export MYSQL_NAME="floci-test-mysql"
export SEARCH_NAME="floci-test-search"
export IOTHUB_NAME="floci-test-iothub"
export ADF_NAME="floci-test-adf"
export RSV_NAME="floci-test-rsv"
export COSMOS_NAME="floci-test-cosmos"
export SB_NAMESPACE_NAME="floci-test-sbns"
export ACR_NAME="flocitestacr"
export ACI_NAME="floci-test-cg"
export PG_NAME="floci-test-pg"
export PG_DB_NAME="floci-test-db"
export PDZ_NAME="privatelink.blob.core.windows.net"
export PDZ_LINK_NAME="floci-test-pdzvnl"
export PE_NAME="floci-test-pe"
export NSG_NAME="floci-test-nsg"
export NSG_RULE_NAME="allow-ssh"
export LB_NAME="floci-test-lb"
export LB_POOL_NAME="floci-test-lb-pool"
export AGW_NAME="floci-test-agw"
export SQL_NAME="floci-test-sql"
export SQL_DB_NAME="floci-test-sqldb"
export SUB_ID="${TF_VAR_subscription_id}"

arm_get() {
    curl -sf -H "Authorization: Bearer fake" \
        "${FLOCI_AZ_ENDPOINT}/$1"
}

kv_get() {
    # The provider writes secrets through the vault's vault.azure.net URI. The
    # emulator also serves the data plane at the ARM base URL, for the vault
    # when exactly one exists, so this reads what the provider wrote.
    curl -sf -H "Authorization: Bearer fake" \
        "${FLOCI_AZ_ENDPOINT}/$1?api-version=7.4"
}
