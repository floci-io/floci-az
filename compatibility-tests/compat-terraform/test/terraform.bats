#!/usr/bin/env bats
# Terraform compatibility tests for floci-az

setup_file() {
    load 'test_helper/common-setup'

    cd "$TF_DIR"

    echo "# === Terraform Compatibility Test ===" >&3
    echo "# Endpoint: $FLOCI_AZ_ENDPOINT" >&3
    echo "# Metadata host: $TF_VAR_metadata_host" >&3

    # Clean any previous state
    rm -rf .terraform .terraform.lock.hcl terraform.tfstate* 2>/dev/null || true

    echo "# --- terraform init ---" >&3
    run terraform init -input=false -no-color
    if [ "$status" -ne 0 ]; then
        echo "# terraform init failed: $output" >&3
        return 1
    fi

    echo "# --- terraform validate ---" >&3
    run terraform validate -no-color
    if [ "$status" -ne 0 ]; then
        echo "# terraform validate failed: $output" >&3
        return 1
    fi

    echo "# --- terraform plan ---" >&3
    run terraform plan -input=false -no-color
    if [ "$status" -ne 0 ]; then
        echo "# terraform plan failed: $output" >&3
        return 1
    fi

    echo "# --- terraform apply ---" >&3
    run terraform apply -input=false -auto-approve -no-color
    if [ "$status" -ne 0 ]; then
        echo "# terraform apply failed: $output" >&3
        return 1
    fi
}

teardown_file() {
    load 'test_helper/common-setup'

    cd "$TF_DIR"

    echo "# --- terraform destroy ---" >&3
    terraform destroy -input=false -auto-approve -no-color || true
}

setup() {
    load 'test_helper/common-setup'
}

# --- Spot Checks ---

@test "Terraform: azurerm_location resolves the configured location" {
    cd "$TF_DIR"
    run terraform output -raw location_display_name
    assert_success
    assert_output "East US"

    run terraform output -raw location_zone_count
    assert_success
    assert_output "3"
}

@test "Terraform: resource group created" {
    run arm_get "subscriptions/${SUB_ID}/resourceGroups/${RG_NAME}"
    assert_success
    assert_output --partial "\"name\""
    assert_output --partial "$RG_NAME"
}

@test "Terraform: storage account created with blob endpoint" {
    run arm_get "subscriptions/${SUB_ID}/resourceGroups/${RG_NAME}/providers/Microsoft.Storage/storageAccounts/${SA_NAME}"
    assert_success
    assert_output --partial "primaryEndpoints"
    assert_output --partial "blob"
}

@test "Terraform: storage account tags read back, so a second plan leaves them unchanged" {
    run arm_get "subscriptions/${SUB_ID}/resourceGroups/${RG_NAME}/providers/Microsoft.Storage/storageAccounts/${SA_NAME}"
    assert_success
    assert_output --partial '"env":"floci-test"'

    # The account still plans other drift (the queue and table encryption key type), so only tags are checked here.
    cd "$TF_DIR"
    run terraform plan -input=false -no-color -target=azurerm_storage_account.sa
    assert_success
    refute_output --partial "~ tags"
    refute_output --partial "+ tags"
}

@test "Terraform: a tag-only change is applied through the account update and leaves no tag drift" {
    cd "$TF_DIR"
    local changed='storage_tags={env="floci-test",stage="updated"}'
    run terraform apply -input=false -auto-approve -no-color -target=azurerm_storage_account.sa -var "$changed"
    assert_success
    run arm_get "subscriptions/${SUB_ID}/resourceGroups/${RG_NAME}/providers/Microsoft.Storage/storageAccounts/${SA_NAME}"
    assert_success
    assert_output --partial '"stage":"updated"'
    run terraform plan -input=false -no-color -target=azurerm_storage_account.sa -var "$changed"
    assert_success
    refute_output --partial "~ tags"

    # Back to the configured tags, so the tests after this one see the account as applied.
    run terraform apply -input=false -auto-approve -no-color -target=azurerm_storage_account.sa
    assert_success
    run arm_get "subscriptions/${SUB_ID}/resourceGroups/${RG_NAME}/providers/Microsoft.Storage/storageAccounts/${SA_NAME}"
    refute_output --partial '"stage"'
}

@test "Terraform: storage account blob properties read back, so a second plan leaves them unchanged" {
    run arm_get "subscriptions/${SUB_ID}/resourceGroups/${RG_NAME}/providers/Microsoft.Storage/storageAccounts/${SA_NAME}/blobServices/default"
    assert_success
    assert_output --partial '"isVersioningEnabled":true'

    # The account still plans other drift (the queue and table encryption key type), so only blob_properties is checked.
    cd "$TF_DIR"
    run terraform plan -input=false -no-color -target=azurerm_storage_account.sa
    assert_success
    refute_output --partial "blob_properties"
}

@test "Terraform: storage management policy stored, so a second plan leaves it unchanged" {
    run arm_get "subscriptions/${SUB_ID}/resourceGroups/${RG_NAME}/providers/Microsoft.Storage/storageAccounts/${SA_NAME}/managementPolicies/default"
    assert_success
    assert_output --partial '"expire-logs"'

    cd "$TF_DIR"
    run terraform plan -input=false -no-color -target=azurerm_storage_management_policy.mp
    assert_success
    refute_output --partial "# azurerm_storage_management_policy.mp"
}

@test "Terraform: storage container listed in blob API" {
    run curl -sf "${FLOCI_AZ_ENDPOINT}/${SA_NAME}?comp=list&restype=container"
    assert_success
    assert_output --partial "$CONTAINER_NAME"
}

@test "Terraform: storage queue listed in queue API" {
    run curl -sf "${FLOCI_AZ_ENDPOINT}/${SA_NAME}-queue?comp=list"
    assert_success
    assert_output --partial "$QUEUE_NAME"
}

@test "Terraform: event grid topic and its event subscription created" {
    run arm_get "subscriptions/${SUB_ID}/resourceGroups/${RG_NAME}/providers/Microsoft.EventGrid/topics/floci-test-egtopic/providers/Microsoft.EventGrid/eventSubscriptions/floci-test-egsub"
    assert_success
    assert_output --partial '"provisioningState":"Succeeded"'
    assert_output --partial "https://127.0.0.1:1/eventgrid"
}

@test "Terraform: event grid topic reads back its tags and local auth setting" {
    run arm_get "subscriptions/${SUB_ID}/resourceGroups/${RG_NAME}/providers/Microsoft.EventGrid/topics/floci-test-egtopic"
    assert_success
    assert_output --partial '"env":"compat"'
    assert_output --partial '"disableLocalAuth":true'
}

@test "Terraform: a plan after apply leaves the event grid topic and subscription unchanged" {
    cd "$TF_DIR"
    run terraform plan -input=false -no-color -detailed-exitcode \
        -target=azurerm_eventgrid_topic.egt -target=azurerm_eventgrid_event_subscription.egs
    assert_success
    assert_output --partial "No changes"
}

@test "Terraform: key vault created with vault URI" {
    run arm_get "subscriptions/${SUB_ID}/resourceGroups/${RG_NAME}/providers/Microsoft.KeyVault/vaults/${KV_NAME}"
    assert_success
    assert_output --partial "vaultUri"
    assert_output --partial "${KV_NAME}.vault.azure.net"
}

@test "Terraform: key vault reads back what the provider wrote" {
    run arm_get "subscriptions/${SUB_ID}/resourceGroups/${RG_NAME}/providers/Microsoft.KeyVault/vaults/${KV_NAME}"
    assert_success
    assert_output --partial '"softDeleteRetentionInDays":7'
    assert_output --partial '"enableSoftDelete":true'
    assert_output --partial '"env":"compat"'
}

@test "Terraform: key vault secret readable via data plane" {
    run kv_get "secrets/${SECRET_NAME}"
    assert_success
    assert_output --partial "hello-from-terraform"
}

@test "Terraform: role assignment on the key vault stored with the role looked up by name" {
    cd "$TF_DIR"
    run terraform output -raw role_assignment_kv_id
    assert_success
    assignment="$output"
    run arm_get "${assignment#/}?api-version=2022-04-01"
    assert_success
    assert_output --partial '/roleDefinitions/4633458b-17de-408a-b874-0445c86b69e6"'
    assert_output --partial '"principalType":"ServicePrincipal"'
    assert_output --partial '"scope":"/subscriptions/'
}

@test "Terraform: role definition data source answers Reader in its subscription form" {
    cd "$TF_DIR"
    run terraform output -raw role_definition_reader_id
    assert_success
    assert_output --partial "/subscriptions/"
    assert_output --partial "/providers/Microsoft.Authorization/roleDefinitions/acdd72a7-3385-48ef-bd42-f606fba81ae7"
}

@test "Terraform: a plan after apply leaves the role assignments unchanged" {
    cd "$TF_DIR"
    run terraform plan -input=false -no-color -detailed-exitcode \
        -target=azurerm_role_assignment.kv_secrets_user -target=azurerm_role_assignment.rg_reader
    assert_success
    assert_output --partial "No changes"
}

@test "Terraform: virtual network created" {
    run arm_get "subscriptions/${SUB_ID}/resourceGroups/${RG_NAME}/providers/Microsoft.Network/virtualNetworks/${VNET_NAME}"
    assert_success
    assert_output --partial "$VNET_NAME"
}

@test "Terraform: network interface has a private IP" {
    run arm_get "subscriptions/${SUB_ID}/resourceGroups/${RG_NAME}/providers/Microsoft.Network/networkInterfaces/${NIC_NAME}"
    assert_success
    assert_output --partial "privateIPAddress"
}

@test "Terraform: NAT gateway lists its public IP, prefix and subnet, and each of them names it" {
    net="subscriptions/${SUB_ID}/resourceGroups/${RG_NAME}/providers/Microsoft.Network"
    run arm_get "${net}/natGateways/${NAT_NAME}?api-version=2025-01-01"
    assert_success
    assert_equal "$(echo "$output" | jq -r '.properties.idleTimeoutInMinutes')" "10"
    assert_equal "$(echo "$output" | jq -r '[.properties.publicIpAddresses[].id | split("/") | last] | join(",")')" "${NAT_NAME}-pip"
    assert_equal "$(echo "$output" | jq -r '[.properties.publicIpPrefixes[].id | split("/") | last] | join(",")')" "${NAT_NAME}-prefix"
    assert_equal "$(echo "$output" | jq -r '[.properties.subnets[].id | split("/") | last] | join(",")')" "${NAT_NAME}-subnet"

    for path in "publicIPAddresses/${NAT_NAME}-pip" "publicIPPrefixes/${NAT_NAME}-prefix" "virtualNetworks/${VNET_NAME}/subnets/${NAT_NAME}-subnet"; do
        run arm_get "${net}/${path}?api-version=2025-01-01"
        assert_success
        assert_equal "$(echo "$output" | jq -r '.properties.natGateway.id | split("/") | last')" "${NAT_NAME}"
    done

    run arm_get "${net}/natGateways/${NAT_NAME}-v2?api-version=2025-01-01"
    assert_success
    assert_equal "$(echo "$output" | jq -r '.sku.name')" "StandardV2"
}

@test "Terraform: a plan after apply leaves the NAT gateways and their associations unchanged" {
    cd "$TF_DIR"
    run terraform plan -input=false -no-color -detailed-exitcode \
        -target=azurerm_nat_gateway_public_ip_association.nat_pip \
        -target=azurerm_nat_gateway_public_ip_prefix_association.nat_prefix \
        -target=azurerm_subnet_nat_gateway_association.nat_subnet -target=azurerm_nat_gateway.nat_v2
    assert_success
    assert_output --partial "No changes"
}

@test "Terraform: destroying the NAT gateway clears its associations and keeps the subnet and public IP" {
    cd "$TF_DIR"
    run terraform destroy -input=false -auto-approve -no-color -target=azurerm_nat_gateway.nat
    assert_success
    assert_output --partial "azurerm_subnet_nat_gateway_association.nat_subnet: Destruction complete"
    assert_output --partial "azurerm_nat_gateway.nat: Destruction complete"

    net="subscriptions/${SUB_ID}/resourceGroups/${RG_NAME}/providers/Microsoft.Network"
    run arm_get "${net}/natGateways/${NAT_NAME}?api-version=2025-01-01"
    assert_failure
    for path in "publicIPAddresses/${NAT_NAME}-pip" "virtualNetworks/${VNET_NAME}/subnets/${NAT_NAME}-subnet"; do
        run arm_get "${net}/${path}?api-version=2025-01-01"
        assert_success
        assert_equal "$(echo "$output" | jq -r '.properties.natGateway')" "null"
    done
}

@test "Terraform: linux virtual machine created with Succeeded state" {
    run arm_get "subscriptions/${SUB_ID}/resourceGroups/${RG_NAME}/providers/Microsoft.Compute/virtualMachines/${VM_NAME}"
    assert_success
    assert_output --partial "Microsoft.Compute/virtualMachines"
    assert_output --partial "Succeeded"
}

@test "Terraform: VM instanceView reports running power state" {
    run arm_get "subscriptions/${SUB_ID}/resourceGroups/${RG_NAME}/providers/Microsoft.Compute/virtualMachines/${VM_NAME}/instanceView"
    assert_success
    assert_output --partial "PowerState/running"
}

@test "Terraform: a plan after apply leaves the linux virtual machine unchanged" {
    # The provider sends an empty additionalCapabilities object; echoing it back planned a block of false flags.
    cd "$TF_DIR"
    run terraform plan -input=false -no-color -detailed-exitcode -target=azurerm_linux_virtual_machine.vm
    assert_success
    assert_output --partial "No changes"
}

@test "Terraform: VM extension created under the VM with its settings and tags, protected settings not returned" {
    run arm_get "subscriptions/${SUB_ID}/resourceGroups/${RG_NAME}/providers/Microsoft.Compute/virtualMachines/${VM_NAME}/extensions/floci-test-vm-script?api-version=2024-03-01"
    assert_success
    assert_equal "$(echo "$output" | jq -r '.type')" "Microsoft.Compute/virtualMachines/extensions"
    assert_equal "$(echo "$output" | jq -r '.properties.provisioningState')" "Succeeded"
    assert_equal "$(echo "$output" | jq -r '.properties.publisher + "/" + .properties.type + "/" + .properties.typeHandlerVersion')" "Microsoft.Azure.Extensions/CustomScript/2.1"
    assert_equal "$(echo "$output" | jq -r '.properties.settings.timestamp')" "20261208"
    assert_equal "$(echo "$output" | jq -r '.properties | has("protectedSettings")')" "false"
    assert_equal "$(echo "$output" | jq -r '.tags.purpose')" "compat"
}

@test "Terraform: a plan after apply leaves the VM extension unchanged" {
    cd "$TF_DIR"
    run terraform plan -input=false -no-color -detailed-exitcode -target=azurerm_virtual_machine_extension.vm_script
    assert_success
    assert_output --partial "No changes"
}

@test "Terraform: managed disk created and attached to the VM" {
    run arm_get "subscriptions/${SUB_ID}/resourceGroups/${RG_NAME}/providers/Microsoft.Compute/disks/floci-test-data-disk?api-version=2023-04-02"
    assert_success
    assert_equal "$(echo "$output" | jq -r '.type')" "Microsoft.Compute/disks"
    assert_equal "$(echo "$output" | jq -r '.sku.name')" "Standard_LRS"
    assert_equal "$(echo "$output" | jq -r '.properties.diskSizeGB')" "4"
    assert_equal "$(echo "$output" | jq -r '.properties.diskState')" "Attached"
    assert_equal "$(echo "$output" | jq -r '.managedBy | ascii_downcase')" "$(echo "subscriptions/${SUB_ID}/resourceGroups/${RG_NAME}/providers/Microsoft.Compute/virtualMachines/${VM_NAME}" | sed 's|^|/|' | tr '[:upper:]' '[:lower:]')"
    assert_equal "$(echo "$output" | jq -r '.tags.purpose')" "compat"
}

@test "Terraform: the VM answers the attached data disk" {
    run arm_get "subscriptions/${SUB_ID}/resourceGroups/${RG_NAME}/providers/Microsoft.Compute/virtualMachines/${VM_NAME}?api-version=2024-03-01"
    assert_success
    assert_equal "$(echo "$output" | jq -r '.properties.storageProfile.dataDisks | length')" "1"
    assert_equal "$(echo "$output" | jq -r '.properties.storageProfile.dataDisks[0].name')" "floci-test-data-disk"
    assert_equal "$(echo "$output" | jq -r '.properties.storageProfile.dataDisks[0].lun')" "0"
    assert_equal "$(echo "$output" | jq -r '.properties.storageProfile.dataDisks[0].createOption')" "Attach"
    assert_equal "$(echo "$output" | jq -r '.properties.storageProfile.dataDisks[0].diskSizeGB')" "4"
}

@test "Terraform: a plan after apply leaves the managed disk and its attachment unchanged" {
    cd "$TF_DIR"
    run terraform plan -input=false -no-color -detailed-exitcode -target=azurerm_managed_disk.data -target=azurerm_virtual_machine_data_disk_attachment.data
    assert_success
    assert_output --partial "No changes"
}

# azurerm grows an attached disk only after reading the Resource SKUs list for the VM's location. floci-az lists
# none, so azurerm powers the VM off, deallocates it, patches the disk and starts the VM again. This runs after the
# plan above, and no later test targets the data disk, so the larger size is left as applied.
@test "Terraform: growing the attached data disk resizes it and leaves the VM running" {
    cd "$TF_DIR"
    run terraform apply -input=false -auto-approve -no-color -target=azurerm_managed_disk.data -var data_disk_size_gb=8
    assert_success
    run arm_get "subscriptions/${SUB_ID}/resourceGroups/${RG_NAME}/providers/Microsoft.Compute/disks/floci-test-data-disk?api-version=2023-04-02"
    assert_success
    assert_equal "$(echo "$output" | jq -r '.properties.diskSizeGB')" "8"
    assert_equal "$(echo "$output" | jq -r '.properties.diskState')" "Attached"
    run arm_get "subscriptions/${SUB_ID}/resourceGroups/${RG_NAME}/providers/Microsoft.Compute/virtualMachines/${VM_NAME}/instanceView"
    assert_success
    assert_output --partial "PowerState/running"
    run terraform plan -input=false -no-color -detailed-exitcode -target=azurerm_managed_disk.data -target=azurerm_virtual_machine_data_disk_attachment.data -var data_disk_size_gb=8
    assert_success
    assert_output --partial "No changes"
}

@test "Terraform: disk encryption set created with its identity and the key's versioned URL" {
    run arm_get "subscriptions/${SUB_ID}/resourceGroups/${RG_NAME}/providers/Microsoft.Compute/diskEncryptionSets/floci-test-des?api-version=2022-03-02"
    assert_success
    assert_equal "$(echo "$output" | jq -r '.identity.type')" "SystemAssigned"
    assert_equal "$(echo "$output" | jq -r '.identity.principalId | test("^[0-9a-f-]{36}$")')" "true"
    assert_equal "$(echo "$output" | jq -r '.properties.activeKey.keyUrl | test("/keys/floci-test-des-key/[^/]+$")')" "true"
    assert_equal "$(echo "$output" | jq -r '.properties.encryptionType')" "EncryptionAtRestWithCustomerKey"
    assert_equal "$(echo "$output" | jq -r '.properties.provisioningState')" "Succeeded"
}

@test "Terraform: the encrypted disk names the set, which lists it as associated" {
    run arm_get "subscriptions/${SUB_ID}/resourceGroups/${RG_NAME}/providers/Microsoft.Compute/disks/floci-test-encrypted-disk?api-version=2023-04-02"
    assert_success
    assert_equal "$(echo "$output" | jq -r '.properties.encryption.type')" "EncryptionAtRestWithCustomerKey"
    assert_equal "$(echo "$output" | jq -r '.properties.encryption.diskEncryptionSetId | ascii_downcase | endswith("/providers/microsoft.compute/diskencryptionsets/floci-test-des")')" "true"

    run arm_get "subscriptions/${SUB_ID}/resourceGroups/${RG_NAME}/providers/Microsoft.Compute/diskEncryptionSets/floci-test-des/associatedResources?api-version=2022-03-02"
    assert_success
    assert_equal "$(echo "$output" | jq -r '.value | length')" "1"
    assert_equal "$(echo "$output" | jq -r '.value[0] | ascii_downcase | endswith("/providers/microsoft.compute/disks/floci-test-encrypted-disk")')" "true"
}

@test "Terraform: a plan after apply leaves the disk encryption set and the encrypted disk unchanged" {
    cd "$TF_DIR"
    run terraform plan -input=false -no-color -detailed-exitcode -target=azurerm_key_vault_key.des -target=azurerm_disk_encryption_set.des -target=azurerm_managed_disk.encrypted
    assert_success
    assert_output --partial "No changes"
}

@test "Terraform: SQL virtual machine registered on its VM, its settings answered when expanded and its login never" {
    run arm_get "subscriptions/${SUB_ID}/resourceGroups/${RG_NAME}/providers/Microsoft.SqlVirtualMachine/sqlVirtualMachines/floci-sqlvm?api-version=2023-10-01&%24expand=*"
    assert_success
    assert_equal "$(echo "$output" | jq -r '.type')" "Microsoft.SqlVirtualMachine/sqlVirtualMachines"
    assert_equal "$(echo "$output" | jq -r '.properties.provisioningState')" "Succeeded"
    assert_equal "$(echo "$output" | jq -r '.properties.sqlImageSku')" "Developer"
    assert_equal "$(echo "$output" | jq -r '.properties.sqlServerLicenseType')" "PAYG"
    assert_equal "$(echo "$output" | jq -r '.properties.serverConfigurationsManagementSettings.sqlInstanceSettings.maxDop')" "2"
    assert_equal "$(echo "$output" | jq -r '.properties.serverConfigurationsManagementSettings.sqlConnectivityUpdateSettings | has("sqlAuthUpdatePassword")')" "false"
}

@test "Terraform: a plan after apply leaves the SQL virtual machine unchanged" {
    cd "$TF_DIR"
    run terraform plan -input=false -no-color -detailed-exitcode -target=azurerm_mssql_virtual_machine.sqlvm
    assert_success
    assert_output --partial "No changes"
}

@test "Terraform: redis cache created with Succeeded state" {
    run arm_get "subscriptions/${SUB_ID}/resourceGroups/${RG_NAME}/providers/Microsoft.Cache/redis/${REDIS_NAME}"
    assert_success
    assert_output --partial "Microsoft.Cache/Redis"
    assert_output --partial "Succeeded"
    assert_output --partial "hostName"
}

@test "Terraform: mysql flexible server properties read back, so a second plan leaves the server unchanged" {
    run arm_get "subscriptions/${SUB_ID}/resourceGroups/${RG_NAME}/providers/Microsoft.DBforMySQL/flexibleServers/${MYSQL_NAME}"
    assert_success
    assert_output --partial '"autoGrow":"Disabled"'
    assert_output --partial '"backupRetentionDays":1'
    assert_output --partial '"customWindow":"Enabled"'

    cd "$TF_DIR"
    run terraform plan -input=false -no-color -detailed-exitcode -target=azurerm_mysql_flexible_server.mysql
    assert_success
    assert_output --partial "No changes"
}

@test "Terraform: sql Entra administrator reads back, so a second plan leaves it unchanged" {
    run arm_get "subscriptions/${SUB_ID}/resourceGroups/${RG_NAME}/providers/Microsoft.Sql/servers/${SQL_NAME}/administrators/ActiveDirectory"
    assert_success
    assert_output --partial '"login":"floci-test-sql-admin"'

    cd "$TF_DIR"
    run terraform plan -input=false -no-color -detailed-exitcode \
        -target=azurerm_mssql_server.sql
    assert_success
    assert_output --partial "No changes"
}

@test "Terraform: mysql Entra administrator reads back, so a second plan leaves it unchanged" {
    run arm_get "subscriptions/${SUB_ID}/resourceGroups/${RG_NAME}/providers/Microsoft.DBforMySQL/flexibleServers/${MYSQL_NAME}/administrators/ActiveDirectory"
    assert_success
    assert_output --partial '"login":"floci-test-mysql-admin"'

    cd "$TF_DIR"
    run terraform plan -input=false -no-color -detailed-exitcode \
        -target=azurerm_mysql_flexible_server_active_directory_administrator.mysql_entra_admin
    assert_success
    assert_output --partial "No changes"
}

@test "Terraform: search service created in the succeeded state with its endpoint" {
    run arm_get "subscriptions/${SUB_ID}/resourceGroups/${RG_NAME}/providers/Microsoft.Search/searchServices/${SEARCH_NAME}?api-version=2025-05-01"
    assert_success
    assert_equal "$(echo "$output" | jq -r '.type')" "Microsoft.Search/searchServices"
    assert_equal "$(echo "$output" | jq -r '.sku.name')" "basic"
    assert_equal "$(echo "$output" | jq -r '.properties.provisioningState')" "succeeded"
    assert_equal "$(echo "$output" | jq -r '.properties.endpoint')" "https://${SEARCH_NAME}.search.windows.net"
}

@test "Terraform: search service primary key is the admin key the service lists" {
    run curl -sf -X POST -H "Authorization: Bearer fake" \
        "${FLOCI_AZ_ENDPOINT}/subscriptions/${SUB_ID}/resourceGroups/${RG_NAME}/providers/Microsoft.Search/searchServices/${SEARCH_NAME}/listAdminKeys?api-version=2025-05-01"
    assert_success
    listed="$(echo "$output" | jq -r '.primaryKey')"
    run terraform -chdir="$TF_DIR" output -raw search_primary_key
    assert_success
    assert_equal "$output" "$listed"
}

@test "Terraform: IoT hub created with its host name, Succeeded and Active" {
    run arm_get "subscriptions/${SUB_ID}/resourceGroups/${RG_NAME}/providers/Microsoft.Devices/IotHubs/${IOTHUB_NAME}?api-version=2023-06-30"
    assert_success
    assert_equal "$(echo "$output" | jq -r '.type')" "Microsoft.Devices/IotHubs"
    assert_equal "$(echo "$output" | jq -r '.sku.name')" "S1"
    assert_equal "$(echo "$output" | jq -r '.properties.provisioningState')" "Succeeded"
    assert_equal "$(echo "$output" | jq -r '.properties.state')" "Active"
    assert_equal "$(echo "$output" | jq -r '.properties.hostName')" "${IOTHUB_NAME}.azure-devices.net"
    assert_equal "$(echo "$output" | jq -r '.properties.routing.routes[0].name')" "floci-route"
    assert_equal "$(echo "$output" | jq -r '.properties.routing.routes[0].condition')" '$body.temperature > 30'

    run terraform -chdir="$TF_DIR" output -raw iothub_hostname
    assert_success
    assert_output "${IOTHUB_NAME}.azure-devices.net"
}

@test "Terraform: IoT hub owner key is the one the hub lists" {
    run curl -sf -X POST -H "Authorization: Bearer fake" \
        "${FLOCI_AZ_ENDPOINT}/subscriptions/${SUB_ID}/resourceGroups/${RG_NAME}/providers/Microsoft.Devices/IotHubs/${IOTHUB_NAME}/IotHubKeys/iothubowner/listkeys?api-version=2023-06-30"
    assert_success
    listed="$(echo "$output" | jq -r '.primaryKey')"
    run terraform -chdir="$TF_DIR" output -raw iothub_owner_primary_key
    assert_success
    assert_equal "$output" "$listed"
}

@test "Terraform: a plan after apply leaves the IoT hub unchanged" {
    cd "$TF_DIR"
    run terraform plan -input=false -no-color -detailed-exitcode -target=azurerm_iothub.iothub
    assert_success
    assert_output --partial "No changes"
}

@test "Terraform: an imported IoT hub plans no changes" {
    cd "$TF_DIR"
    hub_id="$(terraform output -raw iothub_id)"
    run terraform state rm azurerm_iothub.iothub
    assert_success
    run terraform import -input=false -no-color azurerm_iothub.iothub "$hub_id"
    assert_success
    run terraform plan -input=false -no-color -detailed-exitcode -target=azurerm_iothub.iothub
    assert_success
    assert_output --partial "No changes"
}

@test "Terraform: IoT hub consumer group created on the events endpoint" {
    run arm_get "subscriptions/${SUB_ID}/resourceGroups/${RG_NAME}/providers/Microsoft.Devices/IotHubs/${IOTHUB_NAME}/eventHubEndpoints/events/ConsumerGroups/floci-cg?api-version=2023-06-30"
    assert_success
    assert_equal "$(echo "$output" | jq -r '.name')" "floci-cg"
    assert_equal "$(echo "$output" | jq -r '.type')" "Microsoft.Devices/IotHubs/EventHubEndpoints/ConsumerGroups"

    run arm_get "subscriptions/${SUB_ID}/resourceGroups/${RG_NAME}/providers/Microsoft.Devices/IotHubs/${IOTHUB_NAME}/eventHubEndpoints/events/ConsumerGroups?api-version=2023-06-30"
    assert_success
    assert_equal "$(echo "$output" | jq -r '[.value[].name] | join(",")')" '$Default,floci-cg'
}

@test "Terraform: a plan after apply leaves the IoT hub consumer group unchanged" {
    cd "$TF_DIR"
    run terraform plan -input=false -no-color -detailed-exitcode -target=azurerm_iothub_consumer_group.iothub_cg
    assert_success
    assert_output --partial "No changes"
}

@test "Terraform: an imported IoT hub consumer group plans no changes" {
    cd "$TF_DIR"
    cg_id="$(terraform output -raw iothub_consumer_group_id)"
    run terraform state rm azurerm_iothub_consumer_group.iothub_cg
    assert_success
    run terraform import -input=false -no-color azurerm_iothub_consumer_group.iothub_cg "$cg_id"
    assert_success
    run terraform plan -input=false -no-color -detailed-exitcode -target=azurerm_iothub_consumer_group.iothub_cg
    assert_success
    assert_output --partial "No changes"
}

@test "Terraform: destroying the IoT hub consumer group leaves the hub and \$Default" {
    cd "$TF_DIR"
    run terraform destroy -input=false -auto-approve -no-color -target=azurerm_iothub_consumer_group.iothub_cg
    assert_success
    assert_output --partial "azurerm_iothub_consumer_group.iothub_cg: Destruction complete"

    run arm_get "subscriptions/${SUB_ID}/resourceGroups/${RG_NAME}/providers/Microsoft.Devices/IotHubs/${IOTHUB_NAME}/eventHubEndpoints/events/ConsumerGroups/floci-cg?api-version=2023-06-30"
    assert_failure
    run arm_get "subscriptions/${SUB_ID}/resourceGroups/${RG_NAME}/providers/Microsoft.Devices/IotHubs/${IOTHUB_NAME}/eventHubEndpoints/events/ConsumerGroups?api-version=2023-06-30"
    assert_success
    assert_equal "$(echo "$output" | jq -r '[.value[].name] | join(",")')" '$Default'
}

@test "Terraform: destroying the IoT hub removes it" {
    cd "$TF_DIR"
    run terraform destroy -input=false -auto-approve -no-color -target=azurerm_iothub.iothub
    assert_success
    assert_output --partial "azurerm_iothub.iothub: Destruction complete"

    run arm_get "subscriptions/${SUB_ID}/resourceGroups/${RG_NAME}/providers/Microsoft.Devices/IotHubs/${IOTHUB_NAME}?api-version=2023-06-30"
    assert_failure
}

@test "Terraform: Cosmos DB account created Succeeded, with its data-plane endpoint" {
    run arm_get "subscriptions/${SUB_ID}/resourceGroups/${RG_NAME}/providers/Microsoft.DocumentDB/databaseAccounts/${COSMOS_NAME}?api-version=2024-05-15"
    assert_success
    assert_equal "$(echo "$output" | jq -r '.type')" "Microsoft.DocumentDB/databaseAccounts"
    assert_equal "$(echo "$output" | jq -r '.kind')" "GlobalDocumentDB"
    assert_equal "$(echo "$output" | jq -r '.properties.provisioningState')" "Succeeded"
    endpoint="$(echo "$output" | jq -r '.properties.documentEndpoint')"
    assert_equal "${endpoint##*/${COSMOS_NAME}}" "-cosmos/"

    run terraform -chdir="$TF_DIR" output -raw cosmos_endpoint
    assert_success
    # azurerm reaches floci-az over https and the curl above over http: the endpoint follows the caller's scheme.
    assert_equal "${output#*://}" "${endpoint#*://}"
}

@test "Terraform: a Cosmos DB database and container created through ARM are the ones the data plane serves" {
    run curl -sf "${FLOCI_AZ_ENDPOINT}/${COSMOS_NAME}-cosmos/dbs/floci-db/colls/floci-items"
    assert_success
    assert_equal "$(echo "$output" | jq -r '.partitionKey.paths[0]')" "/category"
    assert_equal "$(echo "$output" | jq -r '.defaultTtl')" "3600"
}

@test "Terraform: the Cosmos DB primary key is the one the account lists" {
    run curl -sf -X POST -H "Authorization: Bearer fake" \
        "${FLOCI_AZ_ENDPOINT}/subscriptions/${SUB_ID}/resourceGroups/${RG_NAME}/providers/Microsoft.DocumentDB/databaseAccounts/${COSMOS_NAME}/listKeys?api-version=2024-05-15"
    assert_success
    listed="$(echo "$output" | jq -r '.primaryMasterKey')"
    run terraform -chdir="$TF_DIR" output -raw cosmos_primary_key
    assert_success
    assert_equal "$output" "$listed"
}

@test "Terraform: a plan after apply leaves the Cosmos DB resources unchanged" {
    cd "$TF_DIR"
    run terraform plan -input=false -no-color -detailed-exitcode -target=azurerm_cosmosdb_account.cosmos \
        -target=azurerm_cosmosdb_sql_database.cosmos -target=azurerm_cosmosdb_sql_container.cosmos
    assert_success
    assert_output --partial "No changes"
}

@test "Terraform: Service Bus namespace created Succeeded, with its endpoint and the root rule" {
    run arm_get "subscriptions/${SUB_ID}/resourceGroups/${RG_NAME}/providers/Microsoft.ServiceBus/namespaces/${SB_NAMESPACE_NAME}?api-version=2024-01-01"
    assert_success
    assert_equal "$(echo "$output" | jq -r '.sku.name')" "Standard"
    assert_equal "$(echo "$output" | jq -r '.properties.provisioningState')" "Succeeded"
    assert_equal "$(echo "$output" | jq -r '.properties.serviceBusEndpoint')" "https://${SB_NAMESPACE_NAME}.servicebus.windows.net:443/"

    run curl -sf -X POST -H "Authorization: Bearer fake" \
        "${FLOCI_AZ_ENDPOINT}/subscriptions/${SUB_ID}/resourceGroups/${RG_NAME}/providers/Microsoft.ServiceBus/namespaces/${SB_NAMESPACE_NAME}/AuthorizationRules/RootManageSharedAccessKey/listKeys?api-version=2024-01-01"
    assert_success
    listed="$(echo "$output" | jq -r '.primaryConnectionString')"
    run terraform -chdir="$TF_DIR" output -raw servicebus_root_connection_string
    assert_success
    assert_equal "$output" "$listed"
}

@test "Terraform: a Service Bus queue created through ARM is the queue the Atom API serves" {
    run arm_get "subscriptions/${SUB_ID}/resourceGroups/${RG_NAME}/providers/Microsoft.ServiceBus/namespaces/${SB_NAMESPACE_NAME}/queues/orders?api-version=2024-01-01"
    assert_success
    assert_equal "$(echo "$output" | jq -r '.properties.maxDeliveryCount')" "5"
    assert_equal "$(echo "$output" | jq -r '.properties.lockDuration')" "PT30S"

    run curl -sf "${FLOCI_AZ_ENDPOINT}/devstoreaccount1-servicebus/${SB_NAMESPACE_NAME}/queues/orders"
    assert_success
    assert_output --partial "<MaxDeliveryCount>5</MaxDeliveryCount>"
}

@test "Terraform: the Service Bus subscription rule and the sender rule's key are the stored ones" {
    run arm_get "subscriptions/${SUB_ID}/resourceGroups/${RG_NAME}/providers/Microsoft.ServiceBus/namespaces/${SB_NAMESPACE_NAME}/topics/events/subscriptions/audit/rules/high-priority?api-version=2024-01-01"
    assert_success
    assert_equal "$(echo "$output" | jq -r '.properties.sqlFilter.sqlExpression')" "priority > 5"

    run curl -sf -X POST -H "Authorization: Bearer fake" \
        "${FLOCI_AZ_ENDPOINT}/subscriptions/${SUB_ID}/resourceGroups/${RG_NAME}/providers/Microsoft.ServiceBus/namespaces/${SB_NAMESPACE_NAME}/AuthorizationRules/sender/listKeys?api-version=2024-01-01"
    assert_success
    listed="$(echo "$output" | jq -r '.primaryKey')"
    run terraform -chdir="$TF_DIR" output -raw servicebus_sender_primary_key
    assert_success
    assert_equal "$output" "$listed"
}

@test "Terraform: a plan after apply leaves the Service Bus resources unchanged" {
    cd "$TF_DIR"
    run terraform plan -input=false -no-color -detailed-exitcode \
        -target=azurerm_servicebus_namespace.sb -target=azurerm_servicebus_queue.sb \
        -target=azurerm_servicebus_topic.sb -target=azurerm_servicebus_subscription.sb \
        -target=azurerm_servicebus_subscription_rule.sb -target=azurerm_servicebus_namespace_authorization_rule.sb
    assert_success
    assert_output --partial "No changes"
}

@test "Terraform: destroying the Service Bus namespace removes it and its queue" {
    cd "$TF_DIR"
    run terraform destroy -input=false -auto-approve -no-color -target=azurerm_servicebus_namespace.sb
    assert_success
    assert_output --partial "azurerm_servicebus_namespace.sb: Destruction complete"

    run arm_get "subscriptions/${SUB_ID}/resourceGroups/${RG_NAME}/providers/Microsoft.ServiceBus/namespaces/${SB_NAMESPACE_NAME}?api-version=2024-01-01"
    assert_failure
    run curl -sf "${FLOCI_AZ_ENDPOINT}/devstoreaccount1-servicebus/${SB_NAMESPACE_NAME}/queues/orders"
    assert_failure
}

@test "Terraform: container registry created with Succeeded state" {
    run arm_get "subscriptions/${SUB_ID}/resourceGroups/${RG_NAME}/providers/Microsoft.ContainerRegistry/registries/${ACR_NAME}"
    assert_success
    assert_output --partial "Microsoft.ContainerRegistry/registries"
    assert_output --partial "Succeeded"
    assert_output --partial "loginServer"
}

@test "Terraform: private DNS zone created" {
    run arm_get "subscriptions/${SUB_ID}/resourceGroups/${RG_NAME}/providers/Microsoft.Network/privateDnsZones/${PDZ_NAME}"
    assert_success
    assert_output --partial "Microsoft.Network/privateDnsZones"
    assert_output --partial "Succeeded"
}

@test "Terraform: private DNS zone virtual network link reports Completed" {
    run arm_get "subscriptions/${SUB_ID}/resourceGroups/${RG_NAME}/providers/Microsoft.Network/privateDnsZones/${PDZ_NAME}/virtualNetworkLinks/${PDZ_LINK_NAME}"
    assert_success
    assert_output --partial "Microsoft.Network/privateDnsZones/virtualNetworkLinks"
    assert_output --partial "Completed"
}

@test "Terraform: private endpoint created with synthesized NIC and approved connection" {
    run arm_get "subscriptions/${SUB_ID}/resourceGroups/${RG_NAME}/providers/Microsoft.Network/privateEndpoints/${PE_NAME}"
    assert_success
    assert_output --partial "Microsoft.Network/privateEndpoints"
    assert_output --partial "privateLinkServiceConnections"
    assert_output --partial "networkInterfaces"
    assert_output --partial "Succeeded"
}

@test "Terraform: NSG created with inline rule, child rule, and default rules" {
    run arm_get "subscriptions/${SUB_ID}/resourceGroups/${RG_NAME}/providers/Microsoft.Network/networkSecurityGroups/${NSG_NAME}"
    assert_success
    assert_output --partial "Microsoft.Network/networkSecurityGroups"
    assert_output --partial "allow-https"
    assert_output --partial "${NSG_RULE_NAME}"
    assert_output --partial "DenyAllInBound"
    assert_output --partial "Succeeded"
}

@test "Terraform: load balancer echoes sku and frontend with backend pool" {
    run arm_get "subscriptions/${SUB_ID}/resourceGroups/${RG_NAME}/providers/Microsoft.Network/loadBalancers/${LB_NAME}"
    assert_success
    assert_output --partial "Microsoft.Network/loadBalancers"
    assert_output --partial "Standard"
    assert_output --partial "frontendIPConfigurations"
    assert_output --partial "${LB_POOL_NAME}"
    assert_output --partial "Succeeded"
}

@test "Terraform: application gateway created with listeners and routing rules" {
    run arm_get "subscriptions/${SUB_ID}/resourceGroups/${RG_NAME}/providers/Microsoft.Network/applicationGateways/${AGW_NAME}"
    assert_success
    assert_output --partial "Microsoft.Network/applicationGateways"
    assert_output --partial "httpListeners"
    assert_output --partial "requestRoutingRules"
    assert_output --partial "Running"
    assert_output --partial "Succeeded"
}

@test "Terraform: container group created with Succeeded state" {
    run arm_get "subscriptions/${SUB_ID}/resourceGroups/${RG_NAME}/providers/Microsoft.ContainerInstance/containerGroups/${ACI_NAME}"
    assert_success
    assert_output --partial "Microsoft.ContainerInstance/containerGroups"
    assert_output --partial "Succeeded"
}

@test "Terraform: container group echoes canonical enum casing and resource requests" {
    run arm_get "subscriptions/${SUB_ID}/resourceGroups/${RG_NAME}/providers/Microsoft.ContainerInstance/containerGroups/${ACI_NAME}"
    assert_success
    assert_output --partial "\"osType\":\"Linux\""
    assert_output --partial "\"protocol\":\"TCP\""
    assert_output --partial "memoryInGB"
}

@test "Terraform: template deployment succeeded with an output read live from its storage account" {
    run arm_get "subscriptions/${SUB_ID}/resourceGroups/${RG_NAME}/providers/Microsoft.Resources/deployments/floci-test-deployment?api-version=2020-06-01"
    assert_success
    assert_output --partial '"provisioningState":"Succeeded"'
    run terraform output -raw template_blob_endpoint
    assert_success
    assert_output --partial "flocitesttplsa"
}

@test "Terraform: template deployment lists its module's resource, not the module" {
    run arm_get "subscriptions/${SUB_ID}/resourceGroups/${RG_NAME}/providers/Microsoft.Resources/deployments/floci-test-deployment?api-version=2020-06-01"
    assert_success
    assert_output --partial "userAssignedIdentities/floci-test-module-identity"
    refute_output --partial "deployments/floci-test-module"
}

@test "Terraform: template deployment created a real storage account and container" {
    run arm_get "subscriptions/${SUB_ID}/resourceGroups/${RG_NAME}/providers/Microsoft.Storage/storageAccounts/flocitesttplsa?api-version=2023-01-01"
    assert_success
    assert_output --partial "primaryEndpoints"
    run curl -sf "${FLOCI_AZ_ENDPOINT}/flocitesttplsa?comp=list&restype=container"
    assert_success
    assert_output --partial "tplcontainer"
}

@test "Terraform: mssql server created with its TLS version and connection policy" {
    local server="subscriptions/${SUB_ID}/resourceGroups/${RG_NAME}/providers/Microsoft.Sql/servers/${SQL_NAME}"
    run arm_get "${server}?api-version=2023-08-01-preview"
    assert_success
    assert_output --partial '"fullyQualifiedDomainName":"floci-test-sql.database.windows.net"'
    assert_output --partial '"minimalTlsVersion":"1.2"'

    run arm_get "${server}/connectionPolicies/default?api-version=2023-08-01-preview"
    assert_success
    assert_output --partial '"connectionType":"Default"'
}

@test "Terraform: mssql database online with an integer size and its settings readable" {
    local db="subscriptions/${SUB_ID}/resourceGroups/${RG_NAME}/providers/Microsoft.Sql/servers/${SQL_NAME}/databases/${SQL_DB_NAME}"
    run arm_get "${db}?api-version=2023-08-01-preview"
    assert_success
    assert_output --partial '"status":"Online"'
    assert_output --partial '"maxSizeBytes":1073741824'
    assert_output --partial '"currentServiceObjectiveName":"S0"'

    run arm_get "${db}/transparentDataEncryption/current?api-version=2023-08-01-preview"
    assert_success
    assert_output --partial '"state":"Enabled"'

    run arm_get "${db}/securityAlertPolicies/default?api-version=2023-08-01-preview"
    assert_success
    assert_output --partial '"state":"Disabled"'
}

@test "Terraform: a plan after apply leaves the mssql server and database unchanged" {
    cd "$TF_DIR"
    run terraform plan -input=false -no-color -detailed-exitcode \
        -target=azurerm_mssql_server.sql -target=azurerm_mssql_database.sqldb
    assert_success
    assert_output --partial "No changes"
}

# The destroy in teardown_file ignores failures, so the mssql destroy is checked here.
@test "Terraform: destroying the mssql server removes it and its database" {
    cd "$TF_DIR"
    run terraform destroy -input=false -auto-approve -no-color -target=azurerm_mssql_server.sql
    assert_success
    assert_output --partial "azurerm_mssql_database.sqldb: Destruction complete"
    assert_output --partial "azurerm_mssql_server.sql: Destruction complete"

    run arm_get "subscriptions/${SUB_ID}/resourceGroups/${RG_NAME}/providers/Microsoft.Sql/servers/${SQL_NAME}"
    assert_failure
}

@test "Terraform: linux function app created with its plan, identity and settings" {
    run arm_get "subscriptions/${SUB_ID}/resourceGroups/${RG_NAME}/providers/Microsoft.Web/sites/floci-test-func?api-version=2023-12-01"
    assert_success
    assert_equal "$(echo "$output" | jq -r '.properties.serverFarmId | ascii_downcase | endswith("/serverfarms/floci-test-func-plan")')" "true"
    assert_equal "$(echo "$output" | jq -r '.identity.type')" "SystemAssigned"
    assert_equal "$(echo "$output" | jq -r '.identity.principalId | length > 0')" "true"

    run curl -sf -X POST -H "Authorization: Bearer fake" \
        "${FLOCI_AZ_ENDPOINT}/subscriptions/${SUB_ID}/resourceGroups/${RG_NAME}/providers/Microsoft.Web/sites/floci-test-func/config/appsettings/list?api-version=2023-12-01"
    assert_success
    assert_equal "$(echo "$output" | jq -r '.properties.FLOCI_TEST_MODE')" "compat"
}

@test "Terraform: application insights component created with its connection string and daily cap" {
    run arm_get "subscriptions/${SUB_ID}/resourceGroups/${RG_NAME}/providers/Microsoft.Insights/components/floci-test-appi?api-version=2020-02-02"
    assert_success
    assert_equal "$(echo "$output" | jq -r '.properties.ConnectionString | startswith("InstrumentationKey=")')" "true"

    run arm_get "subscriptions/${SUB_ID}/resourceGroups/${RG_NAME}/providers/Microsoft.Insights/components/floci-test-appi/currentbillingfeatures?api-version=2015-05-01"
    assert_success
    assert_equal "$(echo "$output" | jq -r '.DataVolumeCap.Cap')" "5"
}

@test "Terraform: a plan after apply leaves the function app, its plan and the application insights component unchanged" {
    cd "$TF_DIR"
    run terraform plan -input=false -no-color -detailed-exitcode \
        -target=azurerm_service_plan.func -target=azurerm_application_insights.appi \
        -target=azurerm_linux_function_app.func
    assert_success
    assert_output --partial "No changes"
}

@test "Terraform: metric alert created global on the storage account with its static criterion" {
    run arm_get "subscriptions/${SUB_ID}/resourceGroups/${RG_NAME}/providers/Microsoft.Insights/metricAlerts/floci-test-sa-transactions?api-version=2018-03-01"
    assert_success
    assert_equal "$(echo "$output" | jq -r '.location')" "global"
    assert_equal "$(echo "$output" | jq -r '.properties.scopes[0] | ascii_downcase | endswith("/storageaccounts/flocitestsa")')" "true"
    assert_equal "$(echo "$output" | jq -r '.properties.criteria."odata.type"')" "Microsoft.Azure.Monitor.MultipleResourceMultipleMetricCriteria"
    assert_equal "$(echo "$output" | jq -r '.properties.criteria.allOf[0].metricName')" "Transactions"
    assert_equal "$(echo "$output" | jq -r '.tags.purpose')" "compat"
}

@test "Terraform: a plan after apply leaves the metric alert unchanged" {
    cd "$TF_DIR"
    run terraform plan -input=false -no-color -detailed-exitcode -target=azurerm_monitor_metric_alert.sa_transactions
    assert_success
    assert_output --partial "No changes"
}

@test "Terraform: metric alert notifies the action group" {
    run arm_get "subscriptions/${SUB_ID}/resourceGroups/${RG_NAME}/providers/Microsoft.Insights/metricAlerts/floci-test-sa-transactions?api-version=2018-03-01"
    assert_success
    assert_equal "$(echo "$output" | jq -r '.properties.actions[0].actionGroupId | ascii_downcase | endswith("/actiongroups/floci-test-ops")')" "true"
}

@test "Terraform: action group created global with its email and webhook receivers" {
    run arm_get "subscriptions/${SUB_ID}/resourceGroups/${RG_NAME}/providers/Microsoft.Insights/actionGroups/floci-test-ops?api-version=2023-01-01"
    assert_success
    assert_equal "$(echo "$output" | jq -r '.location')" "global"
    assert_equal "$(echo "$output" | jq -r '.properties.groupShortName')" "flociops"
    assert_equal "$(echo "$output" | jq -r '.properties.enabled')" "true"
    assert_equal "$(echo "$output" | jq -r '.properties.emailReceivers[0].emailAddress')" "oncall@example.com"
    assert_equal "$(echo "$output" | jq -r '.properties.emailReceivers[0].status')" "Enabled"
    assert_equal "$(echo "$output" | jq -r '.properties.webhookReceivers[0].serviceUri')" "https://example.com/hook"
    assert_equal "$(echo "$output" | jq -r '.tags.purpose')" "compat"
}

@test "Terraform: a plan after apply leaves the action group unchanged" {
    cd "$TF_DIR"
    run terraform plan -input=false -no-color -detailed-exitcode -target=azurerm_monitor_action_group.ops
    assert_success
    assert_output --partial "No changes"
}

@test "Terraform: event grid system topic created for the storage account with a system-assigned identity" {
    run arm_get "subscriptions/${SUB_ID}/resourceGroups/${RG_NAME}/providers/Microsoft.EventGrid/systemTopics/floci-test-systopic?api-version=2025-02-15"
    assert_success
    assert_equal "$(echo "$output" | jq -r '.properties.source | ascii_downcase | endswith("/storageaccounts/flocitestsa")')" "true"
    assert_equal "$(echo "$output" | jq -r '.properties.topicType')" "Microsoft.Storage.StorageAccounts"
    assert_equal "$(echo "$output" | jq -r '.identity.principalId | length > 0')" "true"
}

@test "Terraform: a plan after apply leaves the event grid system topic unchanged" {
    cd "$TF_DIR"
    run terraform plan -input=false -no-color -detailed-exitcode -target=azurerm_eventgrid_system_topic.st
    assert_success
    assert_output --partial "No changes"
}

@test "Terraform: event hubs namespace created Succeeded with its network rule set" {
    run arm_get "subscriptions/${SUB_ID}/resourceGroups/${RG_NAME}/providers/Microsoft.EventHub/namespaces/floci-test-ehns?api-version=2024-01-01"
    assert_success
    assert_equal "$(echo "$output" | jq -r '.properties.provisioningState')" "Succeeded"
    assert_equal "$(echo "$output" | jq -r '.sku.name')" "Standard"

    run arm_get "subscriptions/${SUB_ID}/resourceGroups/${RG_NAME}/providers/Microsoft.EventHub/namespaces/floci-test-ehns/networkRuleSets/default?api-version=2024-01-01"
    assert_success
    assert_equal "$(echo "$output" | jq -r '.properties.defaultAction')" "Allow"
}

@test "Terraform: the event hubs namespace connection string is the root rule's" {
    run terraform -chdir="$TF_DIR" output -raw eventhub_namespace_connection_string
    assert_success
    assert_output --partial "SharedAccessKeyName=RootManageSharedAccessKey"
}

@test "Terraform: a plan after apply leaves the event hubs namespace unchanged" {
    cd "$TF_DIR"
    run terraform plan -input=false -no-color -detailed-exitcode -target=azurerm_eventhub_namespace.eh
    assert_success
    assert_output --partial "No changes"
}

@test "Terraform: event hubs created with their partitions and retention" {
    local ns="subscriptions/${SUB_ID}/resourceGroups/${RG_NAME}/providers/Microsoft.EventHub/namespaces/floci-test-ehns"
    run arm_get "${ns}/eventhubs/floci-test-hub?api-version=2024-01-01"
    assert_success
    assert_equal "$(echo "$output" | jq -c '.properties.partitionIds')" '["0","1"]'
    assert_equal "$(echo "$output" | jq -r '.properties.messageRetentionInDays')" "1"

    run arm_get "${ns}/eventhubs/floci-test-hub-hours?api-version=2024-01-01"
    assert_success
    assert_equal "$(echo "$output" | jq -r '.properties.retentionDescription.retentionTimeInHours')" "7"

    run arm_get "${ns}/eventhubs/floci-test-hub/consumergroups?api-version=2024-01-01"
    assert_success
    assert_equal "$(echo "$output" | jq -c '[.value[].name]')" '["$Default","floci-test-group"]'
}

@test "Terraform: the event hub rule's connection string names the hub" {
    run terraform -chdir="$TF_DIR" output -raw eventhub_sender_connection_string
    assert_success
    assert_output --partial "SharedAccessKeyName=floci-test-sender"
    assert_output --partial "EntityPath=floci-test-hub"
}

@test "Terraform: a plan after apply leaves the event hubs, consumer group and rule unchanged" {
    cd "$TF_DIR"
    run terraform plan -input=false -no-color -detailed-exitcode -target=azurerm_eventhub.eh \
        -target=azurerm_eventhub.eh_hours -target=azurerm_eventhub_consumer_group.eh \
        -target=azurerm_eventhub_authorization_rule.eh
    assert_success
    assert_output --partial "No changes"
}

@test "Terraform: changing the event hub's retention updates it in place" {
    cd "$TF_DIR"
    run terraform apply -input=false -auto-approve -no-color -target=azurerm_eventhub.eh -var eventhub_retention_days=3
    assert_success
    assert_output --partial "0 added, 1 changed, 0 destroyed"

    run arm_get "subscriptions/${SUB_ID}/resourceGroups/${RG_NAME}/providers/Microsoft.EventHub/namespaces/floci-test-ehns/eventhubs/floci-test-hub?api-version=2024-01-01"
    assert_success
    assert_equal "$(echo "$output" | jq -r '.properties.retentionDescription.retentionTimeInHours')" "72"

    run terraform apply -input=false -auto-approve -no-color -target=azurerm_eventhub.eh
    assert_success
}

@test "Terraform: destroying the event hub removes it with its consumer group and rule, and keeps the other" {
    cd "$TF_DIR"
    run terraform destroy -input=false -auto-approve -no-color -target=azurerm_eventhub.eh
    assert_success
    assert_output --partial "3 destroyed"

    run arm_get "subscriptions/${SUB_ID}/resourceGroups/${RG_NAME}/providers/Microsoft.EventHub/namespaces/floci-test-ehns/eventhubs?api-version=2024-01-01"
    assert_success
    assert_equal "$(echo "$output" | jq -c '[.value[].name]')" '["floci-test-hub-hours"]'
}

@test "Terraform: event subscription on the system topic stored with its storage queue destination" {
    run arm_get "subscriptions/${SUB_ID}/resourceGroups/${RG_NAME}/providers/Microsoft.EventGrid/systemTopics/floci-test-systopic/eventSubscriptions/floci-test-systopic-sub?api-version=2025-02-15"
    assert_success
    assert_equal "$(echo "$output" | jq -r '.properties.provisioningState')" "Succeeded"
    assert_equal "$(echo "$output" | jq -r '.properties.destination.endpointType')" "StorageQueue"
    assert_equal "$(echo "$output" | jq -r '.properties.destination.properties.queueName')" "floci-test-queue"
    assert_equal "$(echo "$output" | jq -r '.properties.filter.includedEventTypes[0]')" "Microsoft.Storage.BlobCreated"
}

@test "Terraform: a plan after apply leaves the system topic event subscription unchanged" {
    cd "$TF_DIR"
    run terraform plan -input=false -no-color -detailed-exitcode -target=azurerm_eventgrid_system_topic_event_subscription.sts
    assert_success
    assert_output --partial "No changes"
}

@test "Terraform: Log Analytics solution created on the workspace with the plan Azure answers" {
    run arm_get "subscriptions/${SUB_ID}/resourceGroups/${RG_NAME}/providers/Microsoft.OperationsManagement/solutions/ContainerInsights(floci-test-law)?api-version=2015-11-01-preview"
    assert_success
    assert_equal "$(echo "$output" | jq -r '.name')" "ContainerInsights(floci-test-law)"
    assert_equal "$(echo "$output" | jq -r '.plan.name')" "ContainerInsights(floci-test-law)"
    assert_equal "$(echo "$output" | jq -r '.plan.publisher')" "Microsoft"
    assert_equal "$(echo "$output" | jq -r '.plan.product')" "OMSGallery/ContainerInsights"
    assert_equal "$(echo "$output" | jq -r '.properties.provisioningState')" "Succeeded"
    assert_equal "$(echo "$output" | jq -r '.properties.workspaceResourceId | ascii_downcase | endswith("/providers/microsoft.operationalinsights/workspaces/floci-test-law")')" "true"
    assert_equal "$(echo "$output" | jq -r '.tags.purpose')" "compat"
}

@test "Terraform: a plan after apply leaves the Log Analytics workspace and solution unchanged" {
    cd "$TF_DIR"
    run terraform plan -input=false -no-color -detailed-exitcode -target=azurerm_log_analytics_workspace.law -target=azurerm_log_analytics_solution.containers
    assert_success
    assert_output --partial "No changes"
}

@test "Terraform: data factory keeps its identity, global parameter and managed virtual network" {
    adf="subscriptions/${SUB_ID}/resourceGroups/${RG_NAME}/providers/Microsoft.DataFactory/factories/${ADF_NAME}"
    run arm_get "${adf}?api-version=2018-06-01"
    assert_success
    assert_equal "$(echo "$output" | jq -r '.type')" "Microsoft.DataFactory/factories"
    assert_equal "$(echo "$output" | jq -r '.identity.type')" "SystemAssigned"
    assert_equal "$(echo "$output" | jq -r '.properties.publicNetworkAccess')" "Disabled"
    assert_equal "$(echo "$output" | jq -r '.properties.globalParameters.environment.value')" "test"

    run arm_get "${adf}/managedVirtualNetworks/default?api-version=2018-06-01"
    assert_success
    assert_equal "$(echo "$output" | jq -r '.properties.alias')" "${ADF_NAME}"

    run arm_get "${adf}/integrationRuntimes?api-version=2018-06-01"
    assert_success
    assert_equal "$(echo "$output" | jq -r '[.value[].properties.type] | sort | join(",")')" "Managed,SelfHosted"
}

@test "Terraform: the self-hosted runtime's authorization key is the one the service lists" {
    run curl -sf -X POST -H "Authorization: Bearer fake" \
        "${FLOCI_AZ_ENDPOINT}/subscriptions/${SUB_ID}/resourceGroups/${RG_NAME}/providers/Microsoft.DataFactory/factories/${ADF_NAME}/integrationRuntimes/floci-test-ir-self/listAuthKeys?api-version=2018-06-01"
    assert_success
    listed="$(echo "$output" | jq -r '.authKey1')"
    run terraform -chdir="$TF_DIR" output -raw data_factory_runtime_key
    assert_success
    assert_equal "$output" "$listed"
}

@test "Terraform: a plan after apply leaves the data factory and its runtimes unchanged" {
    cd "$TF_DIR"
    run terraform plan -input=false -no-color -detailed-exitcode -target=azurerm_data_factory_integration_runtime_azure.adf_azure -target=azurerm_data_factory_integration_runtime_self_hosted.adf_self_hosted
    assert_success
    assert_output --partial "No changes"
}

@test "Terraform: an imported data factory plans no changes" {
    cd "$TF_DIR"
    adf_id="$(terraform output -raw data_factory_id)"
    run terraform state rm azurerm_data_factory.adf
    assert_success
    run terraform import -input=false -no-color azurerm_data_factory.adf "$adf_id"
    assert_success
    run terraform plan -input=false -no-color -detailed-exitcode -target=azurerm_data_factory.adf
    assert_success
    assert_output --partial "No changes"
}

@test "Terraform: Recovery Services vault keeps its settings" {
    rsv="subscriptions/${SUB_ID}/resourceGroups/${RG_NAME}/providers/Microsoft.RecoveryServices/vaults/${RSV_NAME}"
    run arm_get "${rsv}?api-version=2025-08-01"
    assert_success
    assert_equal "$(echo "$output" | jq -r '.type')" "Microsoft.RecoveryServices/vaults"
    assert_equal "$(echo "$output" | jq -r '.identity.type')" "SystemAssigned"
    assert_equal "$(echo "$output" | jq -r '.properties.redundancySettings.crossRegionRestore')" "Enabled"
    assert_equal "$(echo "$output" | jq -r '.properties.securitySettings.immutabilitySettings.state')" "Unlocked"
    assert_equal "$(echo "$output" | jq -r '.properties.monitoringSettings.azureMonitorAlertSettings.alertsForAllJobFailures')" "Disabled"
}

@test "Terraform: VM backup policies are listed with the vault's own" {
    rsv="subscriptions/${SUB_ID}/resourceGroups/${RG_NAME}/providers/Microsoft.RecoveryServices/vaults/${RSV_NAME}"
    run arm_get "${rsv}/backupPolicies?api-version=2024-10-01"
    assert_success
    assert_equal "$(echo "$output" | jq -r '[.value[].name] | sort | join(",")')" \
        "DefaultPolicy,EnhancedPolicy,HourlyLogBackup,floci-test-enhanced,floci-test-standard"
    assert_equal "$(echo "$output" | jq -r '.value[] | select(.name == "floci-test-standard") | .properties.retentionPolicy.yearlySchedule.retentionDuration.count')" "7"
    assert_equal "$(echo "$output" | jq -r '.value[] | select(.name == "floci-test-enhanced") | .properties.schedulePolicy.hourlySchedule.interval')" "4"
}

@test "Terraform: a plan after apply leaves the Recovery Services vault and its policies unchanged" {
    cd "$TF_DIR"
    run terraform plan -input=false -no-color -detailed-exitcode -target=azurerm_backup_policy_vm.standard -target=azurerm_backup_policy_vm.enhanced
    assert_success
    assert_output --partial "No changes"
}

@test "Terraform: an imported Recovery Services vault and policy plan no changes" {
    cd "$TF_DIR"
    rsv_id="$(terraform output -raw recovery_services_vault_id)"
    run terraform state rm azurerm_backup_policy_vm.standard azurerm_backup_policy_vm.enhanced azurerm_recovery_services_vault.rsv
    assert_success
    run terraform import -input=false -no-color azurerm_recovery_services_vault.rsv "$rsv_id"
    assert_success
    run terraform import -input=false -no-color azurerm_backup_policy_vm.standard "${rsv_id}/backupPolicies/floci-test-standard"
    assert_success
    run terraform import -input=false -no-color azurerm_backup_policy_vm.enhanced "${rsv_id}/backupPolicies/floci-test-enhanced"
    assert_success
    run terraform plan -input=false -no-color -detailed-exitcode -target=azurerm_backup_policy_vm.standard -target=azurerm_backup_policy_vm.enhanced
    assert_success
    assert_output --partial "No changes"
}

@test "Terraform: a protected VM keeps its policy and its disks" {
    rsv="subscriptions/${SUB_ID}/resourceGroups/${RG_NAME}/providers/Microsoft.RecoveryServices/vaults/${RSV_NAME}-vms"
    run arm_get "${rsv}/backupProtectedItems?api-version=2024-10-01"
    assert_success
    assert_equal "$(echo "$output" | jq -r '.value | length')" "1"
    assert_equal "$(echo "$output" | jq -r '.value[0].properties.friendlyName')" "floci-test-vm"
    assert_equal "$(echo "$output" | jq -r '.value[0].properties.policyName')" "floci-test-vms"
    assert_equal "$(echo "$output" | jq -c '.value[0].properties.extendedProperties.diskExclusionProperties.diskLunList')" "[0]"

    run arm_get "${rsv}/backupPolicies/floci-test-vms?api-version=2024-10-01"
    assert_success
    assert_equal "$(echo "$output" | jq -r '.properties.protectedItemsCount')" "1"

    run arm_get "${rsv}/backupPolicies/floci-test-sql?api-version=2024-10-01"
    assert_success
    assert_equal "$(echo "$output" | jq -r '[.properties.subProtectionPolicy[].policyType] | join(",")')" "Full,Differential,Log"
}

# An earlier test resized the disk of the machine, so only the backup resources are looked at.
@test "Terraform: a plan after apply leaves the protected VM and the workload policy unchanged" {
    cd "$TF_DIR"
    run terraform plan -input=false -no-color -target=azurerm_backup_protected_vm.vm -target=azurerm_backup_policy_vm_workload.sql
    assert_success
    refute_output --regexp '# azurerm_backup_[^ ]+ (will|must) be'
}

@test "Terraform: an imported protected VM and workload policy plan no changes" {
    cd "$TF_DIR"
    vm_id="$(terraform output -raw backup_protected_vm_id)"
    run terraform state rm azurerm_backup_protected_vm.vm azurerm_backup_policy_vm_workload.sql
    assert_success
    run terraform import -input=false -no-color azurerm_backup_protected_vm.vm "$vm_id"
    assert_success
    run terraform import -input=false -no-color azurerm_backup_policy_vm_workload.sql "${vm_id%%/backupFabrics/*}/backupPolicies/floci-test-sql"
    assert_success
    run terraform plan -input=false -no-color -target=azurerm_backup_protected_vm.vm -target=azurerm_backup_policy_vm_workload.sql
    assert_success
    refute_output --regexp '# azurerm_backup_[^ ]+ (will|must) be'
}

# Runs last: the destroy in teardown_file ignores failures, and leaves nothing to do when this passes.
@test "Terraform: destroying everything removes the resource group and purges the key vault and the API Management service" {
    cd "$TF_DIR"
    run terraform destroy -input=false -auto-approve -no-color
    assert_success
    assert_output --partial "azurerm_key_vault.kv: Destruction complete"
    assert_output --partial "azurerm_api_management.apim: Destruction complete"
    assert_output --partial "azurerm_resource_group.rg: Destruction complete"

    run curl -s -o /dev/null -w '%{http_code}' -H "Authorization: Bearer fake" \
        "${FLOCI_AZ_ENDPOINT}/subscriptions/${SUB_ID}/resourceGroups/${RG_NAME}?api-version=2021-04-01"
    assert_output "404"

    run curl -s -o /dev/null -w '%{http_code}' -H "Authorization: Bearer fake" \
        "${FLOCI_AZ_ENDPOINT}/subscriptions/${SUB_ID}/providers/Microsoft.KeyVault/locations/eastus/deletedVaults/${KV_NAME}?api-version=2023-02-01"
    assert_output "404"

    # The destroy purges the soft-deleted API Management service too (purge_soft_delete_on_destroy).
    run curl -s -o /dev/null -w '%{http_code}' -H "Authorization: Bearer fake" \
        "${FLOCI_AZ_ENDPOINT}/subscriptions/${SUB_ID}/providers/Microsoft.ApiManagement/locations/eastus/deletedservices/floci-test-apim?api-version=2022-08-01"
    assert_output "404"
}
