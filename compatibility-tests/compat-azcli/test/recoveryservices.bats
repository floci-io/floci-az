#!/usr/bin/env bats
# Recovery Services vaults and VM backup policies through az backup.

setup_file() {
    load 'test_helper/common-setup'

    export RSV_TYPE="Microsoft.RecoveryServices/vaults"
    az group create -n "$RG_NAME" -l "$LOCATION" -o none
    az backup vault create -g "$RG_NAME" -n "$RSV_NAME" -l "$LOCATION" -o none
}

teardown_file() {
    az resource delete -g "$RG_NAME" -n "$RSV_NAME" --resource-type "$RSV_TYPE" -o none 2>/dev/null || true
}

setup() {
    load 'test_helper/common-setup'
}

@test "az backup: vault created in the succeeded state" {
    run az_json backup vault show -g "$RG_NAME" -n "$RSV_NAME"
    assert_success
    assert_equal "$(echo "$output" | jq -r '.name')" "$RSV_NAME"
    assert_equal "$(echo "$output" | jq -r '.properties.provisioningState')" "Succeeded"
    assert_equal "$(echo "$output" | jq -r '.properties.redundancySettings.standardTierStorageRedundancy')" "GeoRedundant"
}

@test "az backup: vault listed in its resource group" {
    run az_json backup vault list -g "$RG_NAME"
    assert_success
    assert_equal "$(echo "$output" | jq -r --arg n "$RSV_NAME" '[.[] | select(.name == $n)] | length')" "1"
}

@test "az backup: a new vault has Azure's default VM policies" {
    run az_json backup policy list -g "$RG_NAME" -v "$RSV_NAME" --backup-management-type AzureIaasVM
    assert_success
    assert_equal "$(echo "$output" | jq -r '[.[].name] | sort | join(",")')" "DefaultPolicy,EnhancedPolicy"
}

@test "az backup: a policy made from the default one keeps its changes" {
    policy="$(az_json backup policy show -g "$RG_NAME" -v "$RSV_NAME" -n DefaultPolicy \
        | jq -c '.name = "weeks" | .properties.retentionPolicy.dailySchedule.retentionDuration.count = 21')"
    run az backup policy create -g "$RG_NAME" -v "$RSV_NAME" -n weeks --backup-management-type AzureIaasVM \
        --policy "$policy" -o none
    assert_success
    run az_json backup policy show -g "$RG_NAME" -v "$RSV_NAME" -n weeks
    assert_success
    assert_equal "$(echo "$output" | jq -r '.properties.retentionPolicy.dailySchedule.retentionDuration.count')" "21"

    run az backup policy delete -g "$RG_NAME" -v "$RSV_NAME" -n weeks -o none
    assert_success
    run az_json backup policy list -g "$RG_NAME" -v "$RSV_NAME" --backup-management-type AzureIaasVM
    assert_equal "$(echo "$output" | jq -r '[.[] | select(.name == "weeks")] | length')" "0"
}

@test "az resource: a deleted vault is gone" {
    run az resource delete -g "$RG_NAME" -n "$RSV_NAME" --resource-type "$RSV_TYPE" -o none
    assert_success
    run az backup vault show -g "$RG_NAME" -n "$RSV_NAME" -o none
    assert_failure
    assert_output --partial "ResourceNotFound"
}
