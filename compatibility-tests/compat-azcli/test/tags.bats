#!/usr/bin/env bats
# The Microsoft.Resources tags API through `az tag`: tags at a resource group and a subscription scope, and the
# subscription's predefined tag names. az drives Tags_*AtScope with begin_* pollers, so a synchronous 200 must settle.

TAGS_RG="floci-tags-rg"

setup_file() {
    load 'test_helper/common-setup'

    az group create -n "$TAGS_RG" -l "$LOCATION" --tags env=dev -o none
}

teardown_file() {
    load 'test_helper/common-setup'

    az group delete -n "$TAGS_RG" --yes -o none 2>/dev/null || true
    az tag delete --resource-id "/subscriptions/$SUB_ID" --yes -o none 2>/dev/null || true
}

setup() {
    load 'test_helper/common-setup'
}

@test "az tag update: merge at a resource group adds to the group's own tags" {
    local rg_id
    rg_id="$(az group show -n "$TAGS_RG" --query id -o tsv)"

    run az_json tag update --resource-id "$rg_id" --operation merge --tags team=core
    assert_success
    assert_equal "$(echo "$output" | jq -r '.name')" "default"
    assert_equal "$(echo "$output" | jq -r '.properties.tags.team')" "core"
    assert_equal "$(echo "$output" | jq -r '.properties.tags.env')" "dev"

    run az_json group show -n "$TAGS_RG"
    assert_success
    assert_equal "$(echo "$output" | jq -r '.tags.team')" "core"
    assert_equal "$(echo "$output" | jq -r '.tags.env')" "dev"
}

@test "az tag update: delete and replace at a resource group" {
    local rg_id
    rg_id="$(az group show -n "$TAGS_RG" --query id -o tsv)"

    run az_json tag update --resource-id "$rg_id" --operation delete --tags env=dev
    assert_success
    assert_equal "$(echo "$output" | jq -r '.properties.tags.env')" "null"

    run az_json tag update --resource-id "$rg_id" --operation replace --tags only=this
    assert_success
    assert_equal "$(echo "$output" | jq -c '.properties.tags')" '{"only":"this"}'
}

@test "az tag create: subscription tags are read back from the subscription" {
    run az_json tag create --resource-id "/subscriptions/$SUB_ID" --tags costCenter=42
    assert_success
    assert_equal "$(echo "$output" | jq -r '.properties.tags.costCenter')" "42"

    run az_json tag list --resource-id "/subscriptions/$SUB_ID"
    assert_success
    assert_equal "$(echo "$output" | jq -r '.properties.tags.costCenter')" "42"

    run az_json rest --method get --url "/subscriptions/$SUB_ID?api-version=2022-12-01"
    assert_success
    assert_equal "$(echo "$output" | jq -r '.tags.costCenter')" "42"
}

@test "az tag create --name: a predefined tag name and value are listed" {
    run az_json tag create --name floci-release
    assert_success
    assert_equal "$(echo "$output" | jq -r '.tagName')" "floci-release"

    run az tag add-value --name floci-release --value v1 -o none
    assert_success

    run az_json tag list
    assert_success
    assert_equal "$(echo "$output" | jq -r '.[] | select(.tagName == "floci-release") | .values[0].tagValue')" "v1"

    run az tag remove-value --name floci-release --value v1
    assert_success
    run az tag delete --name floci-release --yes
    assert_success
}
