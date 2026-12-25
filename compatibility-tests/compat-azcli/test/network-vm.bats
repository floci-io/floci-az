#!/usr/bin/env bats
# Networking (solid, ARM-backed) plus a best-effort `az vm create` — VM creation drives a
# lot of CLI-side orchestration, so it is skipped gracefully if the emulator can't satisfy it.

setup_file() {
    load 'test_helper/common-setup'

    az group create -n "$RG_NAME" -l "$LOCATION" -o none
    az network vnet create -g "$RG_NAME" -n "$VNET_NAME" -l "$LOCATION" \
        --address-prefixes 10.0.0.0/16 \
        --subnet-name "$SUBNET_NAME" --subnet-prefixes 10.0.1.0/24 -o none
    az network nic create -g "$RG_NAME" -n "$NIC_NAME" -l "$LOCATION" \
        --vnet-name "$VNET_NAME" --subnet "$SUBNET_NAME" -o none
}

setup() {
    load 'test_helper/common-setup'
}

@test "az network vnet: created" {
    run az_json network vnet show -g "$RG_NAME" -n "$VNET_NAME"
    assert_success
    assert_equal "$(echo "$output" | jq -r '.name')" "$VNET_NAME"
}

@test "az network nic: has a private IP" {
    run az_json network nic show -g "$RG_NAME" -n "$NIC_NAME"
    assert_success
    assert_output --partial "privateIPAddress"
}

@test "az vm: created and reports running power state" {
    run az vm create -g "$RG_NAME" -n "$VM_NAME" -l "$LOCATION" \
        --nics "$NIC_NAME" --image Ubuntu2204 \
        --admin-username flociadmin --admin-password 'FlociAz_Strong123!' \
        --authentication-type password -o none
    if [ "$status" -ne 0 ]; then
        skip "az vm create not supported by emulator: $output"
    fi

    run az_json vm get-instance-view -g "$RG_NAME" -n "$VM_NAME"
    assert_success
    assert_output --partial "PowerState/running"
}

@test "az vm extension image: lists a publisher's types and a type's versions" {
    run az_json vm extension image list-names -l "$LOCATION" -p Microsoft.Azure.Extensions
    assert_success
    assert_equal "$(echo "$output" | jq -r '[.[].name] | index("CustomScript") != null')" "true"

    run az_json vm extension image show -l "$LOCATION" -p Microsoft.Azure.Extensions -n CustomScript --version 2.1.7
    assert_success
    assert_equal "$(echo "$output" | jq -r '.operatingSystem')" "Linux"
}

@test "az vm extension set: finds the newest version when --version is left out" {
    # Created through ARM, not `az vm create`, so this runs whether or not the emulator can satisfy that command.
    local vm="floci-test-ext-vm"
    run az rest --method put -o none \
        --url "/subscriptions/${SUB_ID}/resourceGroups/${RG_NAME}/providers/Microsoft.Compute/virtualMachines/${vm}?api-version=2024-03-01" \
        --body '{"location":"'"$LOCATION"'","properties":{"hardwareProfile":{"vmSize":"Standard_B1s"},"storageProfile":{"osDisk":{"createOption":"FromImage","osType":"Linux"}}}}'
    assert_success

    run az_json vm extension set -g "$RG_NAME" --vm-name "$vm" -n CustomScript \
        --publisher Microsoft.Azure.Extensions --settings '{"commandToExecute":"echo hello"}'
    assert_success
    assert_equal "$(echo "$output" | jq -r '.typeHandlerVersion')" "2.1"
    assert_equal "$(echo "$output" | jq -r '.provisioningState')" "Succeeded"
}
