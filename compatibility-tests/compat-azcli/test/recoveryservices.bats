#!/usr/bin/env bats
# Recovery Services vaults, backup policies and protected VMs through az backup.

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

@test "az backup: a VM is protected, stopped, deleted and restored" {
    # Created through ARM, so this runs whether or not the emulator can satisfy `az vm create`.
    vm_id="$(az group show -n "$RG_NAME" --query id -o tsv)/providers/Microsoft.Compute/virtualMachines/rsv-vm"
    az rest --method put --url "${FLOCI_AZ_ENDPOINT}${vm_id}?api-version=2024-07-01" -o none --body "{
        \"location\": \"$LOCATION\", \"properties\": {\"hardwareProfile\": {\"vmSize\": \"Standard_B1s\"},
        \"osProfile\": {\"computerName\": \"vm\", \"adminUsername\": \"azureuser\"}}}"
    item=(-g "$RG_NAME" -v "$RSV_NAME" -c rsv-vm -i rsv-vm --backup-management-type AzureIaasVM)

    run az_json backup protection enable-for-vm -g "$RG_NAME" -v "$RSV_NAME" --vm rsv-vm -p DefaultPolicy
    assert_success
    assert_equal "$(echo "$output" | jq -r '.properties.operation + " " + .properties.status')" "ConfigureBackup Completed"
    run az_json backup item show -g "$RG_NAME" -v "$RSV_NAME" -c rsv-vm -n rsv-vm --backup-management-type AzureIaasVM --workload-type VM
    assert_success
    assert_equal "$(echo "$output" | jq -r '.properties.policyName')" "DefaultPolicy"

    run az backup protection disable "${item[@]}" --workload-type VM --yes -o none
    assert_success
    run az backup protection disable "${item[@]}" --workload-type VM --delete-backup-data true --yes -o none
    assert_success
    run az backup protection undelete "${item[@]}" --workload-type VM -o none
    assert_success
    run az_json backup item list -g "$RG_NAME" -v "$RSV_NAME"
    assert_success
    assert_equal "$(echo "$output" | jq -r '.[0].properties.protectionState')" "ProtectionStopped"

    run az backup protection disable "${item[@]}" --workload-type VM --delete-backup-data true --yes -o none
    assert_success
    az resource delete --ids "$vm_id" -o none
}

@test "az resource: a deleted vault is gone" {
    run az resource delete -g "$RG_NAME" -n "$RSV_NAME" --resource-type "$RSV_TYPE" -o none
    assert_success
    run az backup vault show -g "$RG_NAME" -n "$RSV_NAME" -o none
    assert_failure
    assert_output --partial "ResourceNotFound"
}
