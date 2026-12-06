#!/usr/bin/env bats
# Terraform azurerm state backend over HTTPS (*.blob.core.windows.net) using access_key.

arm_put() {
    curl -sf -X PUT \
        -H "Authorization: Bearer fake" \
        -H "Content-Type: application/json" \
        -d "$2" \
        "${FLOCI_AZ_ENDPOINT}/$1" >/dev/null
}

arm_post() {
    curl -sf -X POST \
        -H "Authorization: Bearer fake" \
        -H "Content-Type: application/json" \
        -d "${2:-{}}" \
        "${FLOCI_AZ_ENDPOINT}/$1"
}

arm_delete() {
    curl -sf -X DELETE \
        -H "Authorization: Bearer fake" \
        "${FLOCI_AZ_ENDPOINT}/$1" >/dev/null 2>&1 || true
}

setup_file() {
    load 'test_helper/common-setup'

    export BACKEND_DIR
    BACKEND_DIR="$(mktemp -d)"
    export BACKEND_CREATED_RG=0
    export BACKEND_CREATED_SA=0
    export BACKEND_CREATED_CONTAINER=0

    if ! arm_get "subscriptions/${SUB_ID}/resourceGroups/${RG_NAME}?api-version=2021-04-01" >/dev/null 2>&1; then
        arm_put "subscriptions/${SUB_ID}/resourceGroups/${RG_NAME}?api-version=2021-04-01" \
            '{"location":"eastus"}'
        export BACKEND_CREATED_RG=1
    fi

    if ! arm_get "subscriptions/${SUB_ID}/resourceGroups/${RG_NAME}/providers/Microsoft.Storage/storageAccounts/${SA_NAME}?api-version=2023-01-01" >/dev/null 2>&1; then
        arm_put "subscriptions/${SUB_ID}/resourceGroups/${RG_NAME}/providers/Microsoft.Storage/storageAccounts/${SA_NAME}?api-version=2023-01-01" \
            '{"location":"eastus","kind":"StorageV2","sku":{"name":"Standard_LRS"}}'
        export BACKEND_CREATED_SA=1
    fi

    if ! arm_get "subscriptions/${SUB_ID}/resourceGroups/${RG_NAME}/providers/Microsoft.Storage/storageAccounts/${SA_NAME}/blobServices/default/containers/${CONTAINER_NAME}?api-version=2023-01-01" >/dev/null 2>&1; then
        arm_put "subscriptions/${SUB_ID}/resourceGroups/${RG_NAME}/providers/Microsoft.Storage/storageAccounts/${SA_NAME}/blobServices/default/containers/${CONTAINER_NAME}?api-version=2023-01-01" \
            '{}'
        export BACKEND_CREATED_CONTAINER=1
    fi

    local keys_json access_key
    keys_json="$(arm_post "subscriptions/${SUB_ID}/resourceGroups/${RG_NAME}/providers/Microsoft.Storage/storageAccounts/${SA_NAME}/listKeys?api-version=2023-01-01")"
    access_key="$(echo "$keys_json" | jq -r '.keys[0].value')"
    if [ -z "$access_key" ] || [ "$access_key" = "null" ]; then
        echo "# Failed to read storage account key from ARM listKeys: $keys_json" >&3
        return 1
    fi

    cat > "${BACKEND_DIR}/main.tf" <<EOF
terraform {
  backend "azurerm" {
    storage_account_name = "${SA_NAME}"
    container_name       = "${CONTAINER_NAME}"
    key                  = "backend-test.tfstate"
  }
}

resource "terraform_data" "probe" {
  input = "azurerm-https-backend"
}

output "probe" {
  value = terraform_data.probe.output
}
EOF

    cd "$BACKEND_DIR"

    echo "# --- azurerm backend: terraform init ---" >&3
    run terraform init -input=false -no-color -backend-config="access_key=${access_key}"
    if [ "$status" -ne 0 ]; then
        echo "# terraform init failed: $output" >&3
        return 1
    fi

    echo "# --- azurerm backend: terraform apply ---" >&3
    run terraform apply -auto-approve -input=false -no-color
    if [ "$status" -ne 0 ]; then
        echo "# terraform apply failed: $output" >&3
        return 1
    fi
}

teardown_file() {
    load 'test_helper/common-setup'

    if [ -n "${BACKEND_DIR:-}" ] && [ -d "$BACKEND_DIR" ]; then
        cd "$BACKEND_DIR"
        terraform destroy -auto-approve -input=false -no-color >/dev/null 2>&1 || true
        rm -rf "$BACKEND_DIR"
    fi

    if [ "${BACKEND_CREATED_CONTAINER:-0}" -eq 1 ]; then
        arm_delete "subscriptions/${SUB_ID}/resourceGroups/${RG_NAME}/providers/Microsoft.Storage/storageAccounts/${SA_NAME}/blobServices/default/containers/${CONTAINER_NAME}?api-version=2023-01-01"
    fi
    if [ "${BACKEND_CREATED_SA:-0}" -eq 1 ]; then
        arm_delete "subscriptions/${SUB_ID}/resourceGroups/${RG_NAME}/providers/Microsoft.Storage/storageAccounts/${SA_NAME}?api-version=2023-01-01"
    fi
    if [ "${BACKEND_CREATED_RG:-0}" -eq 1 ]; then
        arm_delete "subscriptions/${SUB_ID}/resourceGroups/${RG_NAME}?api-version=2021-04-01"
    fi
}

setup() {
    load 'test_helper/common-setup'
}

@test "Terraform azurerm backend: init and apply persist state over HTTPS" {
    cd "$BACKEND_DIR"
    run terraform output -raw probe
    assert_success
    assert_output "azurerm-https-backend"

    run terraform state pull
    assert_success
    assert_equal "$(echo "$output" | jq -r '.outputs.probe.value')" "azurerm-https-backend"
    assert_equal "$(echo "$output" | jq -r '.resources[0].type')" "terraform_data"
}

@test "Terraform azurerm backend: plan after apply locks state and shows no changes" {
    cd "$BACKEND_DIR"
    run terraform plan -detailed-exitcode -input=false -no-color
    assert_equal "$status" "0"
}

@test "Terraform azurerm backend: destroy updates remote state cleanly" {
    cd "$BACKEND_DIR"
    run terraform destroy -auto-approve -input=false -no-color
    assert_success

    run terraform state pull
    assert_success
    assert_equal "$(echo "$output" | jq -r '.resources | length')" "0"
}
