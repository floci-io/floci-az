#!/usr/bin/env bats
# Service Bus under azurerm 4.x (Microsoft.ServiceBus 2024-01-01), and the other resources of ../azurerm4/main.tf:
# apply, then a plan with no changes.

setup_file() {
    load 'test_helper/common-setup'
    cd "$TF_DIR/azurerm4"
    rm -rf .terraform .terraform.lock.hcl terraform.tfstate* 2>/dev/null || true

    echo "# --- azurerm 4.x: terraform init ---" >&3
    run terraform init -input=false -no-color
    if [ "$status" -ne 0 ]; then
        echo "# terraform init failed: $output" >&3
        return 1
    fi
    echo "# --- azurerm 4.x: terraform apply ---" >&3
    run terraform apply -auto-approve -input=false -no-color
    if [ "$status" -ne 0 ]; then
        echo "# terraform apply failed: $output" >&3
        return 1
    fi
}

teardown_file() {
    load 'test_helper/common-setup'
    cd "$TF_DIR/azurerm4"
    terraform destroy -auto-approve -input=false -no-color >/dev/null 2>&1 || true
    rm -rf .terraform .terraform.lock.hcl terraform.tfstate* 2>/dev/null || true
}

setup() {
    load 'test_helper/common-setup'
}

@test "azurerm 4.x: a plan after apply shows no changes" {
    cd "$TF_DIR/azurerm4"
    run terraform plan -detailed-exitcode -input=false -no-color
    echo "$output" | grep -E '^\s+[~+-]|must be replaced|will be updated' >&3 || true
    assert_equal "$status" "0"
}

@test "azurerm 4.x: the topic keeps the unbounded default TTL" {
    run arm_get "subscriptions/${SUB_ID}/resourceGroups/floci-test-sb4-rg/providers/Microsoft.ServiceBus/namespaces/floci-test-sb4ns/topics/floci-test-sb4-topic?api-version=2024-01-01"
    assert_success
    assert_equal "$(echo "$output" | jq -r '.properties.defaultMessageTimeToLive')" "P10675199DT2H48M5.4775807S"
}

@test "azurerm 4.x: the subscription keeps batched operations off and its idle timeout" {
    run arm_get "subscriptions/${SUB_ID}/resourceGroups/floci-test-sb4-rg/providers/Microsoft.ServiceBus/namespaces/floci-test-sb4ns/topics/floci-test-sb4-topic/subscriptions/floci-test-sb4-sub?api-version=2024-01-01"
    assert_success
    assert_equal "$(echo "$output" | jq -r '.properties.enableBatchedOperations')" "false"
    assert_equal "$(echo "$output" | jq -r '.properties.autoDeleteOnIdle')" "PT1H"
}

@test "azurerm 4.x: a rule on a Premium namespace applies" {
    run arm_get "subscriptions/${SUB_ID}/resourceGroups/floci-test-sb4-rg/providers/Microsoft.ServiceBus/namespaces/floci-test-sb4prem/AuthorizationRules/floci-test-sb4-rule?api-version=2024-01-01"
    assert_success
}

@test "azurerm 4.x: the Linux consumption plan reads back as reserved with its sku" {
    run arm_get "subscriptions/${SUB_ID}/resourceGroups/floci-test-web4-rg/providers/Microsoft.Web/serverFarms/floci-test-plan-y1?api-version=2023-12-01"
    assert_success
    assert_equal "$(echo "$output" | jq -r '.properties.reserved')" "true"
    assert_equal "$(echo "$output" | jq -r '.sku.name')" "Y1"
}

@test "azurerm 4.x: the elastic premium plan keeps its maximum elastic worker count" {
    run arm_get "subscriptions/${SUB_ID}/resourceGroups/floci-test-web4-rg/providers/Microsoft.Web/serverFarms/floci-test-plan-ep1?api-version=2023-12-01"
    assert_success
    assert_equal "$(echo "$output" | jq -r '.sku.name')" "EP1"
    assert_equal "$(echo "$output" | jq -r '.properties.maximumElasticWorkerCount')" "3"
}

@test "azurerm 4.x: the Azure OpenAI account answers its subdomain endpoint" {
    run arm_get "subscriptions/${SUB_ID}/resourceGroups/floci-test-aoai4-rg/providers/Microsoft.CognitiveServices/accounts/floci-test-aoai4?api-version=2026-03-01"
    assert_success
    assert_equal "$(echo "$output" | jq -r '.kind')" "OpenAI"
    assert_equal "$(echo "$output" | jq -r '.properties.provisioningState')" "Succeeded"
    assert_equal "$(echo "$output" | jq -r '.properties.endpoint')" "https://floci-test-aoai4.openai.azure.com/"

    run terraform -chdir="$TF_DIR/azurerm4" output -raw aoai4_endpoint
    assert_success
    assert_output "https://floci-test-aoai4.openai.azure.com/"
}

@test "azurerm 4.x: the Azure OpenAI primary key is the one the account lists" {
    run curl -sf -X POST -H "Authorization: Bearer fake" \
        "${FLOCI_AZ_ENDPOINT}/subscriptions/${SUB_ID}/resourceGroups/floci-test-aoai4-rg/providers/Microsoft.CognitiveServices/accounts/floci-test-aoai4/listKeys?api-version=2026-03-01"
    assert_success
    listed="$(echo "$output" | jq -r '.key1')"
    run terraform -chdir="$TF_DIR/azurerm4" output -raw aoai4_primary_access_key
    assert_success
    assert_equal "$output" "$listed"
}

@test "azurerm 4.x: the model deployment keeps its model and capacity" {
    run arm_get "subscriptions/${SUB_ID}/resourceGroups/floci-test-aoai4-rg/providers/Microsoft.CognitiveServices/accounts/floci-test-aoai4/deployments/chat?api-version=2026-03-01"
    assert_success
    assert_equal "$(echo "$output" | jq -r '.properties.model.name')" "gpt-4o-mini"
    assert_equal "$(echo "$output" | jq -r '.sku.capacity')" "1"
    assert_equal "$(echo "$output" | jq -r '.properties.currentCapacity')" "1"
}

@test "azurerm 4.x: destroying the Azure OpenAI account purges it" {
    cd "$TF_DIR/azurerm4"
    run terraform destroy -auto-approve -input=false -no-color \
        -target=azurerm_cognitive_deployment.aoai4 -target=azurerm_cognitive_account.aoai4
    assert_success
    assert_output --partial "azurerm_cognitive_account.aoai4: Destruction complete"

    run arm_get "subscriptions/${SUB_ID}/providers/Microsoft.CognitiveServices/locations/eastus/resourceGroups/floci-test-aoai4-rg/deletedAccounts/floci-test-aoai4?api-version=2026-03-01"
    assert_failure
}

@test "azurerm 4.x: the container web app reads back its image, command, settings and connection string" {
    local site="subscriptions/${SUB_ID}/resourceGroups/floci-test-web4-rg/providers/Microsoft.Web/sites/floci-test-web4"
    run arm_get "${site}/config/web?api-version=2023-12-01"
    assert_success
    assert_equal "$(echo "$output" | jq -r '.properties.linuxFxVersion')" "DOCKER|index.docker.io/hashicorp/http-echo:latest"
    assert_equal "$(echo "$output" | jq -r '.properties.appCommandLine')" "-listen=:5678 -text=hello-from-floci-test-web4"

    run curl -sf -X POST -H "Authorization: Bearer fake" \
        "${FLOCI_AZ_ENDPOINT}/${site}/config/appsettings/list?api-version=2023-12-01"
    assert_success
    assert_equal "$(echo "$output" | jq -r '.properties.WEBSITES_PORT')" "5678"

    run curl -sf -X POST -H "Authorization: Bearer fake" \
        "${FLOCI_AZ_ENDPOINT}/${site}/config/connectionstrings/list?api-version=2023-12-01"
    assert_success
    assert_equal "$(echo "$output" | jq -r '.properties.orders.type')" "SQLAzure"
}

# The emulator runs with app-service.mocked=false, so the first request pulls and starts the site's image.
@test "azurerm 4.x: the container web app answers on its default hostname" {
    run terraform -chdir="$TF_DIR/azurerm4" output -raw web4_default_hostname
    assert_success
    assert_output "floci-test-web4.azurewebsites.net"

    run curl -sf --max-time 300 -H "Host: floci-test-web4.azurewebsites.net" "${FLOCI_AZ_ENDPOINT}/"
    assert_success
    assert_output --partial "hello-from-floci-test-web4"
}

# azurerm's zip_deploy_file posted the package to the site's Kudu host during apply.
@test "azurerm 4.x: the Node web app's zip deploy is its active Kudu deployment" {
    local site="subscriptions/${SUB_ID}/resourceGroups/floci-test-web4-rg/providers/Microsoft.Web/sites/floci-test-node4"
    run arm_get "${site}?api-version=2023-12-01"
    assert_success
    assert_equal "$(echo "$output" | jq -r '.properties.siteConfig.linuxFxVersion')" "NODE|20-lts"
    assert_equal "$(echo "$output" | jq -r '.properties.hostNameSslStates[] | select(.hostType == "Repository") | .name')" \
        "floci-test-node4.scm.azurewebsites.net"

    run curl -sf -X POST -H "Authorization: Bearer fake" \
        "${FLOCI_AZ_ENDPOINT}/${site}/config/publishingcredentials/list?api-version=2023-12-01"
    assert_success
    local user password
    user="$(echo "$output" | jq -r '.properties.publishingUserName')"
    password="$(echo "$output" | jq -r '.properties.publishingPassword')"

    run curl -sf -u "${user}:${password}" "https://floci-test-node4.scm.azurewebsites.net/api/deployments/latest"
    assert_success
    assert_equal "$(echo "$output" | jq -r '.status')" "4"
    assert_equal "$(echo "$output" | jq -r '.active')" "true"
}

# The emulator runs with app-service.mocked=false, so the first request starts node:20-slim with the deployed package.
@test "azurerm 4.x: the Node web app runs its deployed package on its default hostname" {
    run terraform -chdir="$TF_DIR/azurerm4" output -raw node4_default_hostname
    assert_success
    assert_output "floci-test-node4.azurewebsites.net"

    run curl -sf --max-time 300 -H "Host: floci-test-node4.azurewebsites.net" "${FLOCI_AZ_ENDPOINT}/"
    assert_success
    assert_output "hello-from-floci-test-node4 from-zip-deploy"
}

# The site's WEBSITE_RUN_FROM_PACKAGE is the blob's URL with a SAS: the first request fetches it and starts node:20-slim.
@test "azurerm 4.x: the Node web app that runs from a package URL serves the blob's package" {
    run terraform -chdir="$TF_DIR/azurerm4" output -raw pkg4_default_hostname
    assert_success
    assert_output "floci-test-pkg4.azurewebsites.net"

    run curl -sf --max-time 300 -H "Host: floci-test-pkg4.azurewebsites.net" "${FLOCI_AZ_ENDPOINT}/"
    assert_success
    assert_output "hello-from-floci-test-pkg4"
}

# A slot is a site of its own: the first request to its host starts its own http-echo container.
@test "azurerm 4.x: the container web app's staging slot runs on its own hostname" {
    run terraform -chdir="$TF_DIR/azurerm4" output -raw web4_staging_default_hostname
    assert_success
    assert_output "floci-test-web4-staging.azurewebsites.net"

    run curl -sf --max-time 300 -H "Host: floci-test-web4-staging.azurewebsites.net" "${FLOCI_AZ_ENDPOINT}/"
    assert_success
    assert_output --partial "hello-from-floci-test-web4-staging"
}

# azurerm_web_app_active_slot swapped the blue slot into production during apply.
@test "azurerm 4.x: the active slot's content serves the site's production hostname" {
    local site="subscriptions/${SUB_ID}/resourceGroups/floci-test-web4-rg/providers/Microsoft.Web/sites/floci-test-swap4"
    run arm_get "${site}?api-version=2023-12-01"
    assert_success
    assert_equal "$(echo "$output" | jq -r '.properties.slotSwapStatus.sourceSlotName')" "blue"
    assert_equal "$(echo "$output" | jq -r '.properties.slotSwapStatus.destinationSlotName')" "production"

    run curl -sf --max-time 300 -H "Host: floci-test-swap4.azurewebsites.net" "${FLOCI_AZ_ENDPOINT}/"
    assert_success
    assert_output --partial "hello-from-floci-test-swap4-blue"
}
