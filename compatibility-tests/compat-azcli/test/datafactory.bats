#!/usr/bin/env bats
# Azure Data Factory through the generic az resource commands: az datafactory needs an extension. az picks the
# api-version from the provider's list, so this covers the provider registration too.

setup_file() {
    load 'test_helper/common-setup'

    export ADF_TYPE="Microsoft.DataFactory/factories"
    az group create -n "$RG_NAME" -l "$LOCATION" -o none
    az resource create -g "$RG_NAME" -n "$ADF_NAME" --resource-type "$ADF_TYPE" -l "$LOCATION" \
        --properties '{"publicNetworkAccess": "Enabled"}' -o none
}

teardown_file() {
    az resource delete -g "$RG_NAME" -n "$ADF_NAME" --resource-type "$ADF_TYPE" -o none 2>/dev/null || true
}

setup() {
    load 'test_helper/common-setup'
}

@test "az resource: data factory created in the succeeded state" {
    run az_json resource show -g "$RG_NAME" -n "$ADF_NAME" --resource-type "$ADF_TYPE"
    assert_success
    assert_equal "$(echo "$output" | jq -r '.name')" "$ADF_NAME"
    assert_equal "$(echo "$output" | jq -r '.type')" "$ADF_TYPE"
    assert_equal "$(echo "$output" | jq -r '.properties.provisioningState')" "Succeeded"
    assert_equal "$(echo "$output" | jq -r '.properties.publicNetworkAccess')" "Enabled"
}

@test "az resource: data factory listed in its resource group" {
    run az_json resource list -g "$RG_NAME" --resource-type "$ADF_TYPE"
    assert_success
    assert_equal "$(echo "$output" | jq -r --arg n "$ADF_NAME" '[.[] | select(.name == $n)] | length')" "1"
}

@test "az resource: tagging a data factory keeps its properties" {
    run az resource tag -g "$RG_NAME" -n "$ADF_NAME" --resource-type "$ADF_TYPE" --tags env=test -o none
    assert_success
    run az_json resource show -g "$RG_NAME" -n "$ADF_NAME" --resource-type "$ADF_TYPE"
    assert_success
    assert_equal "$(echo "$output" | jq -r '.tags.env')" "test"
    assert_equal "$(echo "$output" | jq -r '.properties.publicNetworkAccess')" "Enabled"
}

@test "az resource: integration runtime created under its data factory" {
    run az resource create -g "$RG_NAME" -n ir1 --namespace Microsoft.DataFactory --parent "factories/$ADF_NAME" \
        --resource-type integrationRuntimes --properties '{"type": "SelfHosted"}' -o none
    assert_success
    run az_json resource show -g "$RG_NAME" -n ir1 --namespace Microsoft.DataFactory --parent "factories/$ADF_NAME" \
        --resource-type integrationRuntimes
    assert_success
    assert_equal "$(echo "$output" | jq -r '.properties.type')" "SelfHosted"
}

@test "az resource: a deleted data factory is gone" {
    run az resource delete -g "$RG_NAME" -n "$ADF_NAME" --resource-type "$ADF_TYPE" -o none
    assert_success
    run az resource show -g "$RG_NAME" -n "$ADF_NAME" --resource-type "$ADF_TYPE" -o none
    assert_failure
    assert_output --partial "ResourceNotFound"
}
