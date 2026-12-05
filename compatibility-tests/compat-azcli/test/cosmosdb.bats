#!/usr/bin/env bats
# Azure Cosmos DB: the Microsoft.DocumentDB management plane (accounts, SQL databases and containers) via az/ARM,
# and the data plane serving what it creates.

setup_file() {
    load 'test_helper/common-setup'

    az group create -n "$RG_NAME" -l "$LOCATION" -o none
    az cosmosdb create -n "$COSMOS_NAME" -g "$RG_NAME" --locations regionName="$LOCATION" -o none
}

teardown_file() {
    load 'test_helper/common-setup'

    az cosmosdb delete -n "$COSMOS_NAME" -g "$RG_NAME" --yes -o none 2>/dev/null || true
}

setup() {
    load 'test_helper/common-setup'
}

@test "az cosmosdb: created Succeeded with its data-plane endpoint" {
    run az_json cosmosdb show -n "$COSMOS_NAME" -g "$RG_NAME"
    assert_success
    assert_equal "$(echo "$output" | jq -r '.name')" "$COSMOS_NAME"
    assert_equal "$(echo "$output" | jq -r '.kind')" "GlobalDocumentDB"
    assert_equal "$(echo "$output" | jq -r '.provisioningState')" "Succeeded"
    endpoint="$(echo "$output" | jq -r '.documentEndpoint')"
    assert_equal "${endpoint##*/${COSMOS_NAME}}" "-cosmos/"
}

@test "az cosmosdb: listed in its resource group, and its name is taken" {
    run az_json cosmosdb list -g "$RG_NAME"
    assert_success
    assert_equal "$(echo "$output" | jq -r --arg n "$COSMOS_NAME" '[.[] | select(.name == $n)] | length')" "1"

    run az cosmosdb check-name-exists -n "$COSMOS_NAME" -o tsv
    assert_success
    assert_output "true"
}

@test "az cosmosdb keys list: the keys, read-only keys and connection strings" {
    run az_json cosmosdb keys list -n "$COSMOS_NAME" -g "$RG_NAME"
    assert_success
    assert [ -n "$(echo "$output" | jq -r '.primaryMasterKey')" ]

    run az_json cosmosdb keys list -n "$COSMOS_NAME" -g "$RG_NAME" --type read-only-keys
    assert_success
    assert [ -n "$(echo "$output" | jq -r '.primaryReadonlyMasterKey')" ]

    run az_json cosmosdb keys list -n "$COSMOS_NAME" -g "$RG_NAME" --type connection-strings
    assert_success
    assert_equal "$(echo "$output" | jq -r '.connectionStrings | length')" "4"
    assert_equal "$(echo "$output" | jq -r '.connectionStrings[0].description')" "Primary SQL Connection String"
}

@test "az cosmosdb sql: a database and container are the ones the data plane serves" {
    run az cosmosdb sql database create -a "$COSMOS_NAME" -g "$RG_NAME" -n floci-db -o none
    assert_success
    run az cosmosdb sql container create -a "$COSMOS_NAME" -g "$RG_NAME" -d floci-db -n floci-items \
        --partition-key-path /category --throughput 400 -o none
    assert_success

    run az_json cosmosdb sql container show -a "$COSMOS_NAME" -g "$RG_NAME" -d floci-db -n floci-items
    assert_success
    assert_equal "$(echo "$output" | jq -r '.resource.partitionKey.paths[0]')" "/category"

    run az_json cosmosdb sql container throughput show -a "$COSMOS_NAME" -g "$RG_NAME" -d floci-db -n floci-items
    assert_success
    assert_equal "$(echo "$output" | jq -r '.resource.throughput')" "400"

    run curl -sf "${FLOCI_AZ_ENDPOINT}/${COSMOS_NAME}-cosmos/dbs/floci-db/colls/floci-items"
    assert_success
    assert_equal "$(echo "$output" | jq -r '.partitionKey.paths[0]')" "/category"

    run az_json cosmosdb sql database list -a "$COSMOS_NAME" -g "$RG_NAME"
    assert_success
    assert_equal "$(echo "$output" | jq -r '[.[] | select(.name == "floci-db")] | length')" "1"
}

@test "az cosmosdb sql: deleting the container and database removes them from the data plane" {
    run az cosmosdb sql container delete -a "$COSMOS_NAME" -g "$RG_NAME" -d floci-db -n floci-items --yes -o none
    assert_success
    run az cosmosdb sql database delete -a "$COSMOS_NAME" -g "$RG_NAME" -n floci-db --yes -o none
    assert_success

    run curl -s -o /dev/null -w '%{http_code}' "${FLOCI_AZ_ENDPOINT}/${COSMOS_NAME}-cosmos/dbs/floci-db"
    assert_output "404"
}

@test "az cosmosdb delete: the account is gone" {
    run az cosmosdb delete -n "$COSMOS_NAME" -g "$RG_NAME" --yes -o none
    assert_success
    run az cosmosdb check-name-exists -n "$COSMOS_NAME" -o tsv
    assert_success
    assert_output "false"
}
