#!/usr/bin/env bats
# Storage accounts under azurerm 5.x (Microsoft.Storage 2025-08-01): apply, then a plan with no changes.

setup_file() {
    load 'test_helper/common-setup'
    cd "$TF_DIR/azurerm5"
    rm -rf .terraform .terraform.lock.hcl terraform.tfstate* 2>/dev/null || true

    echo "# --- azurerm 5.x: terraform init ---" >&3
    run terraform init -input=false -no-color
    if [ "$status" -ne 0 ]; then
        echo "# terraform init failed: $output" >&3
        return 1
    fi
    echo "# --- azurerm 5.x: terraform apply ---" >&3
    run terraform apply -auto-approve -input=false -no-color
    if [ "$status" -ne 0 ]; then
        echo "# terraform apply failed: $output" >&3
        return 1
    fi
}

teardown_file() {
    load 'test_helper/common-setup'
    cd "$TF_DIR/azurerm5"
    terraform destroy -auto-approve -input=false -no-color >/dev/null 2>&1 || true
    rm -rf .terraform .terraform.lock.hcl terraform.tfstate* 2>/dev/null || true
}

setup() {
    load 'test_helper/common-setup'
}

@test "azurerm 5.x: a plan after apply shows no changes" {
    cd "$TF_DIR/azurerm5"
    run terraform plan -detailed-exitcode -input=false -no-color
    echo "$output" | grep -E '^\s+[~+-]|must be replaced|will be updated' >&3 || true
    assert_equal "$status" "0"
}

@test "azurerm 5.x: the storage account reports no migration in progress" {
    run arm_get "subscriptions/${SUB_ID}/resourceGroups/floci-test-st5-rg/providers/Microsoft.Storage/storageAccounts/flocitestst5/accountMigrations/default?api-version=2025-08-01"
    assert_success
    assert_equal "$(echo "$output" | jq -r '.properties.targetSkuName')" "Standard_LRS"
    assert_equal "$(echo "$output" | jq -r '.properties.migrationStatus')" "null"
}
