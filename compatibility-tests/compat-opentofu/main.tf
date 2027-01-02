variable "storage_tags" {
  description = "The storage account's tags; a test applies a changed set to exercise the tag update."
  type        = map(string)
  default     = { env = "floci-test" }
}

variable "data_disk_size_gb" {
  description = "The attached data disk's size; a test applies a larger one to exercise the resize of an attached disk."
  type        = number
  default     = 4
}

variable "location" {
  type    = string
  default = "eastus"
}

# Reads GET /subscriptions/{sub}/locations; azurerm matches the entry by name and regionType Physical.
data "azurerm_location" "current" {
  location = var.location
}

output "location_display_name" {
  value = data.azurerm_location.current.display_name
}

output "location_zone_count" {
  value = length(data.azurerm_location.current.zone_mappings)
}

resource "azurerm_resource_group" "rg" {
  name     = "floci-test-rg"
  location = var.location
}

resource "azurerm_storage_account" "sa" {
  name                     = "flocitestsa"
  resource_group_name      = azurerm_resource_group.rg.name
  location                 = azurerm_resource_group.rg.location
  account_tier             = "Standard"
  account_replication_type = "LRS"

  blob_properties {
    versioning_enabled = true

    delete_retention_policy {
      days = 7
    }

    container_delete_retention_policy {
      days = 7
    }

    cors_rule {
      allowed_headers    = ["*"]
      allowed_methods    = ["GET", "PUT"]
      allowed_origins    = ["https://example.com"]
      exposed_headers    = ["*"]
      max_age_in_seconds = 3600
    }
  }

  tags = var.storage_tags
}

resource "azurerm_storage_management_policy" "mp" {
  storage_account_id = azurerm_storage_account.sa.id

  rule {
    name    = "expire-logs"
    enabled = true

    filters {
      blob_types   = ["blockBlob"]
      prefix_match = ["logs/"]
    }

    actions {
      base_blob {
        delete_after_days_since_modification_greater_than = 30
      }
    }
  }
}

resource "azurerm_storage_container" "sc" {
  name               = "floci-test-container"
  storage_account_id = azurerm_storage_account.sa.id
}

resource "azurerm_storage_queue" "sq" {
  name               = "floci-test-queue"
  storage_account_id = azurerm_storage_account.sa.id
}

resource "azurerm_eventgrid_topic" "egt" {
  name                = "floci-test-egtopic"
  location            = azurerm_resource_group.rg.location
  resource_group_name = azurerm_resource_group.rg.name
  local_auth_enabled  = false

  tags = {
    env = "compat"
  }
}

# The webhook is unreachable on purpose: the validation handshake fails quietly and the subscription is still created.
resource "azurerm_eventgrid_event_subscription" "egs" {
  name  = "floci-test-egsub"
  scope = azurerm_eventgrid_topic.egt.id

  webhook_endpoint {
    url = "https://127.0.0.1:1/eventgrid"
  }
}

resource "azurerm_key_vault" "kv" {
  name                = "floci-test-kv"
  location            = azurerm_resource_group.rg.location
  resource_group_name = azurerm_resource_group.rg.name
  tenant_id           = var.tenant_id
  sku_name            = "standard"

  rbac_authorization_enabled = false
  soft_delete_retention_days = 7
  purge_protection_enabled   = false

  tags = {
    env = "compat"
  }
}

resource "azurerm_key_vault_secret" "secret" {
  name         = "floci-test-secret"
  value        = "hello-from-opentofu"
  key_vault_id = azurerm_key_vault.kv.id
}

# RBAC (#567): a managed identity granted a built-in role on the Key Vault, looked up by name, and Reader on the
# resource group by the role's id from the data source. azurerm lists the role by name, checks the name is free,
# PUTs, then reads the assignment until it answers five times in a row.
resource "azurerm_user_assigned_identity" "rbac" {
  name                = "floci-test-rbac-id"
  location            = azurerm_resource_group.rg.location
  resource_group_name = azurerm_resource_group.rg.name
}

data "azurerm_role_definition" "reader" {
  name  = "Reader"
  scope = azurerm_resource_group.rg.id
}

resource "azurerm_role_assignment" "kv_secrets_user" {
  scope                = azurerm_key_vault.kv.id
  role_definition_name = "Key Vault Secrets User"
  principal_id         = azurerm_user_assigned_identity.rbac.principal_id
  principal_type       = "ServicePrincipal"
}

resource "azurerm_role_assignment" "rg_reader" {
  scope              = azurerm_resource_group.rg.id
  role_definition_id = data.azurerm_role_definition.reader.id
  principal_id       = azurerm_user_assigned_identity.rbac.principal_id
}

output "role_assignment_kv_id" {
  value = azurerm_role_assignment.kv_secrets_user.id
}

output "role_definition_reader_id" {
  value = data.azurerm_role_definition.reader.id
}

resource "azurerm_virtual_network" "vnet" {
  name                = "floci-test-vnet"
  address_space       = ["10.0.0.0/16"]
  location            = azurerm_resource_group.rg.location
  resource_group_name = azurerm_resource_group.rg.name
}

resource "azurerm_subnet" "subnet" {
  name                 = "floci-test-subnet"
  resource_group_name  = azurerm_resource_group.rg.name
  virtual_network_name = azurerm_virtual_network.vnet.name
  address_prefixes     = ["10.0.1.0/24"]
}

resource "azurerm_network_interface" "nic" {
  name                = "floci-test-nic"
  location            = azurerm_resource_group.rg.location
  resource_group_name = azurerm_resource_group.rg.name

  ip_configuration {
    name                          = "internal"
    subnet_id                     = azurerm_subnet.subnet.id
    private_ip_address_allocation = "Dynamic"
  }
}

resource "azurerm_linux_virtual_machine" "vm" {
  name                  = "floci-test-vm"
  resource_group_name   = azurerm_resource_group.rg.name
  location              = azurerm_resource_group.rg.location
  size                  = "Standard_B1s"
  admin_username        = "azureuser"
  network_interface_ids = [azurerm_network_interface.nic.id]

  admin_password                  = "FlociAz_Strong123!"
  disable_password_authentication = false

  os_disk {
    caching              = "ReadWrite"
    storage_account_type = "Standard_LRS"
  }

  source_image_reference {
    publisher = "Canonical"
    offer     = "0001-com-ubuntu-server-jammy"
    sku       = "22_04-lts"
    version   = "latest"
  }
}

# protected_settings is write-only: Azure never returns it, and neither does floci-az. The script is the only
# entry point: Custom Script refuses one that also sets commandToExecute.
resource "azurerm_virtual_machine_extension" "vm_script" {
  name                       = "floci-test-vm-script"
  virtual_machine_id         = azurerm_linux_virtual_machine.vm.id
  publisher                  = "Microsoft.Azure.Extensions"
  type                       = "CustomScript"
  type_handler_version       = "2.1"
  auto_upgrade_minor_version = true

  settings = jsonencode({
    timestamp = 20261208
  })

  protected_settings = jsonencode({
    script = "ZWNobyBmbG9jaQ=="
  })

  tags = {
    purpose = "compat"
  }
}

# A data disk attached the way azurerm attaches one: it reads the VM, appends the disk to storageProfile.dataDisks
# and writes the VM back.
resource "azurerm_managed_disk" "data" {
  name                 = "floci-test-data-disk"
  resource_group_name  = azurerm_resource_group.rg.name
  location             = azurerm_resource_group.rg.location
  storage_account_type = "Standard_LRS"
  create_option        = "Empty"
  disk_size_gb         = var.data_disk_size_gb

  tags = {
    purpose = "compat"
  }
}

resource "azurerm_virtual_machine_data_disk_attachment" "data" {
  managed_disk_id    = azurerm_managed_disk.data.id
  virtual_machine_id = azurerm_linux_virtual_machine.vm.id
  lun                = 0
  caching            = "ReadWrite"
}

# A disk encryption set over a key in the vault, and a disk that names it. azurerm creates the set with the key's
# versioned URL, and reads the set back for its encryption type before it creates the disk.
resource "azurerm_key_vault_key" "des" {
  name         = "floci-test-des-key"
  key_vault_id = azurerm_key_vault.kv.id
  key_type     = "RSA"
  key_size     = 2048
  key_opts     = ["wrapKey", "unwrapKey"]
}

resource "azurerm_disk_encryption_set" "des" {
  name                = "floci-test-des"
  resource_group_name = azurerm_resource_group.rg.name
  location            = azurerm_resource_group.rg.location
  key_vault_key_id    = azurerm_key_vault_key.des.id

  identity {
    type = "SystemAssigned"
  }

  tags = {
    purpose = "compat"
  }
}

resource "azurerm_managed_disk" "encrypted" {
  name                   = "floci-test-encrypted-disk"
  resource_group_name    = azurerm_resource_group.rg.name
  location               = azurerm_resource_group.rg.location
  storage_account_type   = "Standard_LRS"
  create_option          = "Empty"
  disk_size_gb           = 4
  disk_encryption_set_id = azurerm_disk_encryption_set.des.id
}

# A VM made from a SQL Server image and its SQL virtual machine, which azurerm names after the VM and reads back with
# $expand=*. The secrets it sends are never answered.
resource "azurerm_network_interface" "sqlvm" {
  name                = "floci-test-sqlvm-nic"
  location            = azurerm_resource_group.rg.location
  resource_group_name = azurerm_resource_group.rg.name

  ip_configuration {
    name                          = "internal"
    subnet_id                     = azurerm_subnet.subnet.id
    private_ip_address_allocation = "Dynamic"
  }
}

resource "azurerm_windows_virtual_machine" "sqlvm" {
  name                  = "floci-sqlvm"
  resource_group_name   = azurerm_resource_group.rg.name
  location              = azurerm_resource_group.rg.location
  size                  = "Standard_D2s_v3"
  admin_username        = "azureuser"
  admin_password        = "FlociAz_Strong123!"
  network_interface_ids = [azurerm_network_interface.sqlvm.id]

  os_disk {
    caching              = "ReadWrite"
    storage_account_type = "Standard_LRS"
  }

  source_image_reference {
    publisher = "MicrosoftSQLServer"
    offer     = "sql2022-ws2022"
    sku       = "sqldev-gen2"
    version   = "latest"
  }
}

resource "azurerm_mssql_virtual_machine" "sqlvm" {
  virtual_machine_id               = azurerm_windows_virtual_machine.sqlvm.id
  sql_license_type                 = "PAYG"
  sql_connectivity_port            = 1433
  sql_connectivity_type            = "PRIVATE"
  sql_connectivity_update_username = "sqladmin"
  sql_connectivity_update_password = "FlociAz_Strong123!"

  sql_instance {
    max_dop = 2
  }

  tags = {
    purpose = "compat"
  }
}

resource "azurerm_redis_cache" "redis" {
  name                 = "floci-test-redis"
  resource_group_name  = azurerm_resource_group.rg.name
  location             = azurerm_resource_group.rg.location
  capacity             = 0
  family               = "C"
  sku_name             = "Basic"
  non_ssl_port_enabled = true
  minimum_tls_version  = "1.2"
}

# azurerm dereferences storage.autoGrow, autoIoScaling and logOnDisk on every read, so a server answered without
# them crashes the provider. The non-default values check that each one is stored.
resource "azurerm_mysql_flexible_server" "mysql" {
  name                   = "floci-test-mysql"
  resource_group_name    = azurerm_resource_group.rg.name
  location               = azurerm_resource_group.rg.location
  version                = "8.0.21"
  administrator_login    = "mysqladmin"
  administrator_password = "FlociAz_Strong123!"
  sku_name               = "B_Standard_B1ms"
  backup_retention_days  = 1

  storage {
    size_gb           = 32
    auto_grow_enabled = false
  }

  maintenance_window {
    day_of_week  = 3
    start_hour   = 2
    start_minute = 30
  }
}

resource "azurerm_mysql_flexible_server_active_directory_administrator" "mysql_entra_admin" {
  server_id   = azurerm_mysql_flexible_server.mysql.id
  identity_id = azurerm_user_assigned_identity.rbac.id
  login       = "floci-test-mysql-admin"
  object_id   = "33333333-3333-3333-3333-333333333333"
  tenant_id   = var.tenant_id
}

resource "azurerm_postgresql_flexible_server" "pg" {
  name                          = "floci-test-pg"
  resource_group_name           = azurerm_resource_group.rg.name
  location                      = azurerm_resource_group.rg.location
  version                       = "16"
  administrator_login           = "psqladmin"
  administrator_password        = "FlociAz_Strong123!"
  storage_mb                    = 32768
  sku_name                      = "B_Standard_B1ms"
  public_network_access_enabled = false

  lifecycle {
    ignore_changes = [zone]
  }
}

resource "azurerm_postgresql_flexible_server_database" "pgdb" {
  name      = "floci-test-db"
  server_id = azurerm_postgresql_flexible_server.pg.id
  charset   = "UTF8"
  collation = "en_US.utf8"
}

resource "azurerm_postgresql_flexible_server_firewall_rule" "pgfw" {
  name             = "AllowAll"
  server_id        = azurerm_postgresql_flexible_server.pg.id
  start_ip_address = "0.0.0.0"
  end_ip_address   = "255.255.255.255"
}

# Entra-only: password sign-in off, so the provider sends no administrator login.
resource "azurerm_postgresql_flexible_server" "pg_entra" {
  name                          = "floci-test-pg-entra"
  resource_group_name           = azurerm_resource_group.rg.name
  location                      = azurerm_resource_group.rg.location
  version                       = "16"
  storage_mb                    = 32768
  sku_name                      = "B_Standard_B1ms"
  public_network_access_enabled = true

  authentication {
    active_directory_auth_enabled = true
    password_auth_enabled         = false
    tenant_id                     = var.tenant_id
  }

  lifecycle {
    ignore_changes = [zone]
  }
}

resource "azurerm_postgresql_flexible_server_active_directory_administrator" "pg_entra_admin" {
  server_name         = azurerm_postgresql_flexible_server.pg_entra.name
  resource_group_name = azurerm_resource_group.rg.name
  tenant_id           = var.tenant_id
  object_id           = "22222222-2222-2222-2222-222222222222"
  principal_name      = "floci-test-pg-admin"
  principal_type      = "ServicePrincipal"
}

resource "azurerm_subnet" "pe_subnet" {
  name                 = "floci-test-pe-subnet"
  resource_group_name  = azurerm_resource_group.rg.name
  virtual_network_name = azurerm_virtual_network.vnet.name
  address_prefixes     = ["10.0.2.0/24"]
}

resource "azurerm_private_dns_zone" "pdz" {
  name                = "privatelink.blob.core.windows.net"
  resource_group_name = azurerm_resource_group.rg.name
}

resource "azurerm_private_dns_zone_virtual_network_link" "pdzvnl" {
  name                  = "floci-test-pdzvnl"
  resource_group_name   = azurerm_resource_group.rg.name
  private_dns_zone_name = azurerm_private_dns_zone.pdz.name
  virtual_network_id    = azurerm_virtual_network.vnet.id
}

resource "azurerm_private_endpoint" "pe" {
  name                = "floci-test-pe"
  location            = azurerm_resource_group.rg.location
  resource_group_name = azurerm_resource_group.rg.name
  subnet_id           = azurerm_subnet.pe_subnet.id

  private_service_connection {
    name                           = "floci-test-psc"
    private_connection_resource_id = azurerm_storage_account.sa.id
    subresource_names              = ["blob"]
    is_manual_connection           = false
  }

  private_dns_zone_group {
    name                 = "floci-test-pdzg"
    private_dns_zone_ids = [azurerm_private_dns_zone.pdz.id]
  }
}

output "private_dns_zone_id" {
  value = azurerm_private_dns_zone.pdz.id
}

output "private_endpoint_id" {
  value = azurerm_private_endpoint.pe.id
}

output "vm_id" {
  value = azurerm_linux_virtual_machine.vm.id
}

output "postgres_fqdn" {
  value = azurerm_postgresql_flexible_server.pg.fqdn
}

output "redis_hostname" {
  value = azurerm_redis_cache.redis.hostname
}

output "redis_primary_access_key" {
  value     = azurerm_redis_cache.redis.primary_access_key
  sensitive = true
}

output "storage_account_name" {
  value = azurerm_storage_account.sa.name
}

output "key_vault_name" {
  value = azurerm_key_vault.kv.name
}

output "key_vault_uri" {
  value = azurerm_key_vault.kv.vault_uri
}

resource "azurerm_container_registry" "acr" {
  name                = "flocitestacr"
  resource_group_name = azurerm_resource_group.rg.name
  location            = azurerm_resource_group.rg.location
  sku                 = "Basic"
  admin_enabled       = true
}

output "acr_login_server" {
  value = azurerm_container_registry.acr.login_server
}

# ── Network type synthesis: NSG / Load Balancer / Application Gateway ────────

resource "azurerm_network_security_group" "nsg" {
  name                = "floci-test-nsg"
  location            = azurerm_resource_group.rg.location
  resource_group_name = azurerm_resource_group.rg.name

  security_rule {
    name                       = "allow-https"
    priority                   = 100
    direction                  = "Inbound"
    access                     = "Allow"
    protocol                   = "Tcp"
    source_port_range          = "*"
    destination_port_range     = "443"
    source_address_prefix      = "*"
    destination_address_prefix = "*"
  }
}

resource "azurerm_network_security_rule" "ssh" {
  name                        = "allow-ssh"
  priority                    = 200
  direction                   = "Inbound"
  access                      = "Allow"
  protocol                    = "Tcp"
  source_port_range           = "*"
  destination_port_range      = "22"
  source_address_prefix       = "10.0.0.0/8"
  destination_address_prefix  = "*"
  resource_group_name         = azurerm_resource_group.rg.name
  network_security_group_name = azurerm_network_security_group.nsg.name
}

resource "azurerm_public_ip" "lb_pip" {
  name                = "floci-test-lb-pip"
  location            = azurerm_resource_group.rg.location
  resource_group_name = azurerm_resource_group.rg.name
  allocation_method   = "Static"
  sku                 = "Standard"
}

resource "azurerm_lb" "lb" {
  name                = "floci-test-lb"
  location            = azurerm_resource_group.rg.location
  resource_group_name = azurerm_resource_group.rg.name
  sku                 = "Standard"

  frontend_ip_configuration {
    name                 = "frontend"
    public_ip_address_id = azurerm_public_ip.lb_pip.id
  }
}

resource "azurerm_lb_backend_address_pool" "pool" {
  name            = "floci-test-lb-pool"
  loadbalancer_id = azurerm_lb.lb.id
}

resource "azurerm_lb_probe" "probe" {
  name            = "floci-test-lb-probe"
  loadbalancer_id = azurerm_lb.lb.id
  port            = 8080
}

resource "azurerm_lb_rule" "rule" {
  name                           = "floci-test-lb-rule"
  loadbalancer_id                = azurerm_lb.lb.id
  protocol                       = "Tcp"
  frontend_port                  = 80
  backend_port                   = 8080
  frontend_ip_configuration_name = "frontend"
  backend_address_pool_ids       = [azurerm_lb_backend_address_pool.pool.id]
  probe_id                       = azurerm_lb_probe.probe.id
}

# ── NAT gateway with a public IP, a public IP prefix and a subnet ─────────────

resource "azurerm_subnet" "nat_subnet" {
  name                 = "floci-test-nat-subnet"
  resource_group_name  = azurerm_resource_group.rg.name
  virtual_network_name = azurerm_virtual_network.vnet.name
  address_prefixes     = ["10.0.4.0/24"]
}

resource "azurerm_public_ip" "nat_pip" {
  name                = "floci-test-nat-pip"
  location            = azurerm_resource_group.rg.location
  resource_group_name = azurerm_resource_group.rg.name
  allocation_method   = "Static"
  sku                 = "Standard"
}

resource "azurerm_public_ip_prefix" "nat_prefix" {
  name                = "floci-test-nat-prefix"
  location            = azurerm_resource_group.rg.location
  resource_group_name = azurerm_resource_group.rg.name
  prefix_length       = 31
}

resource "azurerm_nat_gateway" "nat" {
  name                    = "floci-test-nat"
  location                = azurerm_resource_group.rg.location
  resource_group_name     = azurerm_resource_group.rg.name
  sku_name                = "Standard"
  idle_timeout_in_minutes = 10
}

resource "azurerm_nat_gateway_public_ip_association" "nat_pip" {
  nat_gateway_id       = azurerm_nat_gateway.nat.id
  public_ip_address_id = azurerm_public_ip.nat_pip.id
}

resource "azurerm_nat_gateway_public_ip_prefix_association" "nat_prefix" {
  nat_gateway_id      = azurerm_nat_gateway.nat.id
  public_ip_prefix_id = azurerm_public_ip_prefix.nat_prefix.id
}

resource "azurerm_subnet_nat_gateway_association" "nat_subnet" {
  subnet_id      = azurerm_subnet.nat_subnet.id
  nat_gateway_id = azurerm_nat_gateway.nat.id
}

resource "azurerm_nat_gateway" "nat_v2" {
  name                = "floci-test-nat-v2"
  location            = azurerm_resource_group.rg.location
  resource_group_name = azurerm_resource_group.rg.name
  sku_name            = "StandardV2"
}

resource "azurerm_subnet" "agw_subnet" {
  name                 = "floci-test-agw-subnet"
  resource_group_name  = azurerm_resource_group.rg.name
  virtual_network_name = azurerm_virtual_network.vnet.name
  address_prefixes     = ["10.0.3.0/24"]
}

resource "azurerm_public_ip" "agw_pip" {
  name                = "floci-test-agw-pip"
  location            = azurerm_resource_group.rg.location
  resource_group_name = azurerm_resource_group.rg.name
  allocation_method   = "Static"
  sku                 = "Standard"
}

resource "azurerm_application_gateway" "agw" {
  name                = "floci-test-agw"
  location            = azurerm_resource_group.rg.location
  resource_group_name = azurerm_resource_group.rg.name

  sku {
    name     = "Standard_v2"
    tier     = "Standard_v2"
    capacity = 1
  }

  gateway_ip_configuration {
    name      = "gwip"
    subnet_id = azurerm_subnet.agw_subnet.id
  }

  frontend_port {
    name = "port80"
    port = 80
  }

  frontend_ip_configuration {
    name                 = "feip"
    public_ip_address_id = azurerm_public_ip.agw_pip.id
  }

  backend_address_pool {
    name = "bepool"
  }

  backend_http_settings {
    name                  = "behttp"
    cookie_based_affinity = "Disabled"
    port                  = 8080
    protocol              = "Http"
    request_timeout       = 30
  }

  http_listener {
    name                           = "listener"
    frontend_ip_configuration_name = "feip"
    frontend_port_name             = "port80"
    protocol                       = "Http"
  }

  request_routing_rule {
    name                       = "rule1"
    priority                   = 100
    rule_type                  = "Basic"
    http_listener_name         = "listener"
    backend_address_pool_name  = "bepool"
    backend_http_settings_name = "behttp"
  }
}

output "lb_id" {
  value = azurerm_lb.lb.id
}

output "nsg_id" {
  value = azurerm_network_security_group.nsg.id
}

output "application_gateway_id" {
  value = azurerm_application_gateway.agw.id
}

# ── Azure Container Instances ────────────────────────────────────────────────

resource "azurerm_container_group" "aci" {
  name                = "floci-test-cg"
  location            = azurerm_resource_group.rg.location
  resource_group_name = azurerm_resource_group.rg.name
  os_type             = "Linux"
  ip_address_type     = "Public"
  restart_policy      = "Always"

  container {
    name   = "web"
    image  = "hashicorp/http-echo:latest"
    cpu    = "0.5"
    memory = "0.5"

    ports {
      port     = 5678
      protocol = "TCP"
    }

    environment_variables = {
      PLAIN = "visible"
    }

    secure_environment_variables = {
      SECRET = "hunter2"
    }
  }
}

output "aci_ip" {
  value = azurerm_container_group.aci.ip_address
}

# ── Azure SQL Database ───────────────────────────────────────────────────────
# azurerm reads the server's connection policy, restorable dropped databases (and, from 4.x, its Express
# vulnerability assessment), and the database's transparent data encryption, security alert policy and backup
# retention policies on every refresh, so each must answer for the plan after apply to be empty.

resource "azurerm_mssql_server" "sql" {
  name                         = "floci-test-sql"
  resource_group_name          = azurerm_resource_group.rg.name
  location                     = azurerm_resource_group.rg.location
  version                      = "12.0"
  administrator_login          = "sqladmin"
  administrator_login_password = "FlociAz_Strong123!"
  minimum_tls_version          = "1.2"

  azuread_administrator {
    login_username = "floci-test-sql-admin"
    object_id      = "44444444-4444-4444-4444-444444444444"
    tenant_id      = var.tenant_id
  }
}

resource "azurerm_mssql_database" "sqldb" {
  name      = "floci-test-sqldb"
  server_id = azurerm_mssql_server.sql.id
  sku_name  = "S0"

  tags = {
    env = "floci-test"
  }
}

output "mssql_server_fqdn" {
  value = azurerm_mssql_server.sql.fully_qualified_domain_name
}

# ── ARM template deployment ──────────────────────────────────────────────────

resource "azurerm_resource_group_template_deployment" "tpl" {
  name                = "floci-test-deployment"
  resource_group_name = azurerm_resource_group.rg.name
  deployment_mode     = "Incremental"

  parameters_content = jsonencode({
    accountName = { value = "flocitesttplsa" }
  })

  template_content = jsonencode({
    "$schema"      = "https://schema.management.azure.com/schemas/2019-04-01/deploymentTemplate.json#"
    contentVersion = "1.0.0.0"
    parameters = {
      accountName = { type = "string" }
    }
    resources = [
      {
        type       = "Microsoft.Storage/storageAccounts"
        apiVersion = "2023-01-01"
        name       = "[parameters('accountName')]"
        location   = "[resourceGroup().location]"
        kind       = "StorageV2"
        sku        = { name = "Standard_LRS" }
      },
      {
        type       = "Microsoft.Storage/storageAccounts/blobServices/containers"
        apiVersion = "2023-01-01"
        name       = "[concat(parameters('accountName'), '/default/tplcontainer')]"
        dependsOn  = ["[resourceId('Microsoft.Storage/storageAccounts', parameters('accountName'))]"]
        properties = {}
      },
      {
        type       = "Microsoft.Resources/deployments"
        apiVersion = "2022-09-01"
        name       = "floci-test-module"
        properties = {
          mode = "Incremental"
          template = {
            "$schema"      = "https://schema.management.azure.com/schemas/2019-04-01/deploymentTemplate.json#"
            contentVersion = "1.0.0.0"
            resources = [
              {
                type       = "Microsoft.ManagedIdentity/userAssignedIdentities"
                apiVersion = "2023-01-31"
                name       = "floci-test-module-identity"
                location   = "[resourceGroup().location]"
              }
            ]
          }
        }
      }
    ]
    outputs = {
      blobEndpoint = {
        type  = "string"
        value = "[reference(parameters('accountName')).primaryEndpoints.blob]"
      }
    }
  })
}

output "template_blob_endpoint" {
  value = jsondecode(azurerm_resource_group_template_deployment.tpl.output_content).blobEndpoint.value
}

resource "azurerm_search_service" "search" {
  name                = "floci-test-search"
  resource_group_name = azurerm_resource_group.rg.name
  location            = azurerm_resource_group.rg.location
  sku                 = "basic"
}

# azurerm purges the soft-deleted service on destroy (purge_soft_delete_on_destroy defaults to true), so the destroy
# test below goes through DeletedServices_GetByName and DeletedServices_Purge. Consumption skips the portal settings.
resource "azurerm_api_management" "apim" {
  name                = "floci-test-apim"
  resource_group_name = azurerm_resource_group.rg.name
  location            = azurerm_resource_group.rg.location
  publisher_name      = "floci-az"
  publisher_email     = "iac@example.com"
  sku_name            = "Consumption_0"
}

output "search_service_id" {
  value = azurerm_search_service.search.id
}

output "search_primary_key" {
  value     = azurerm_search_service.search.primary_key
  sensitive = true
}

resource "azurerm_iothub" "iothub" {
  name                = "floci-test-iothub"
  resource_group_name = azurerm_resource_group.rg.name
  location            = azurerm_resource_group.rg.location
  tags                = { env = "floci-test" }

  sku {
    name     = "S1"
    capacity = 1
  }

  # Inline, so the route adds no hub write: azurerm waits about two minutes after each one, and the separate
  # azurerm_iothub_route resource would write the hub again.
  route {
    name           = "floci-route"
    source         = "DeviceMessages"
    condition      = "$body.temperature > 30"
    endpoint_names = ["events"]
    enabled        = true
  }
}

output "iothub_id" {
  value = azurerm_iothub.iothub.id
}

output "iothub_hostname" {
  value = azurerm_iothub.iothub.hostname
}

output "iothub_owner_primary_key" {
  value     = one([for policy in azurerm_iothub.iothub.shared_access_policy : policy.primary_key if policy.key_name == "iothubowner"])
  sensitive = true
}

# The account's data plane is served at {endpoint}, i.e. /floci-test-cosmos-cosmos/ on floci-az; its database and
# container are the data plane's own. azurerm waits 30 s after the account PUT before it polls, whatever the answer.
resource "azurerm_cosmosdb_account" "cosmos" {
  name                = "floci-test-cosmos"
  location            = azurerm_resource_group.rg.location
  resource_group_name = azurerm_resource_group.rg.name
  offer_type          = "Standard"
  kind                = "GlobalDocumentDB"
  tags                = { env = "floci-test" }

  consistency_policy {
    consistency_level = "Session"
  }

  geo_location {
    location          = azurerm_resource_group.rg.location
    failover_priority = 0
  }
}

resource "azurerm_cosmosdb_sql_database" "cosmos" {
  name                = "floci-db"
  resource_group_name = azurerm_resource_group.rg.name
  account_name        = azurerm_cosmosdb_account.cosmos.name
}

resource "azurerm_cosmosdb_sql_container" "cosmos" {
  name                = "floci-items"
  resource_group_name = azurerm_resource_group.rg.name
  account_name        = azurerm_cosmosdb_account.cosmos.name
  database_name       = azurerm_cosmosdb_sql_database.cosmos.name
  partition_key_paths = ["/category"]
  throughput          = 400
  default_ttl         = 3600
}

output "cosmos_endpoint" {
  value = azurerm_cosmosdb_account.cosmos.endpoint
}

output "cosmos_primary_key" {
  value     = azurerm_cosmosdb_account.cosmos.primary_key
  sensitive = true
}

resource "azurerm_servicebus_namespace" "sb" {
  name                = "floci-test-sbns"
  location            = azurerm_resource_group.rg.location
  resource_group_name = azurerm_resource_group.rg.name
  sku                 = "Standard"

  tags = {
    env = "floci-test"
  }
}

resource "azurerm_servicebus_queue" "sb" {
  name                                 = "orders"
  namespace_id                         = azurerm_servicebus_namespace.sb.id
  max_delivery_count                   = 5
  lock_duration                        = "PT30S"
  dead_lettering_on_message_expiration = true
}

resource "azurerm_servicebus_topic" "sb" {
  name         = "events"
  namespace_id = azurerm_servicebus_namespace.sb.id
}

resource "azurerm_servicebus_subscription" "sb" {
  name               = "audit"
  topic_id           = azurerm_servicebus_topic.sb.id
  max_delivery_count = 3
}

resource "azurerm_servicebus_subscription_rule" "sb" {
  name            = "high-priority"
  subscription_id = azurerm_servicebus_subscription.sb.id
  filter_type     = "SqlFilter"
  sql_filter      = "priority > 5"
}

resource "azurerm_servicebus_namespace_authorization_rule" "sb" {
  name         = "sender"
  namespace_id = azurerm_servicebus_namespace.sb.id
  listen       = false
  send         = true
  manage       = false
}

output "servicebus_namespace_id" {
  value = azurerm_servicebus_namespace.sb.id
}

output "servicebus_root_connection_string" {
  value     = azurerm_servicebus_namespace.sb.default_primary_connection_string
  sensitive = true
}

output "servicebus_sender_primary_key" {
  value     = azurerm_servicebus_namespace_authorization_rule.sb.primary_key
  sensitive = true
}

resource "azurerm_iothub_consumer_group" "iothub_cg" {
  name                   = "floci-cg"
  iothub_name            = azurerm_iothub.iothub.name
  eventhub_endpoint_name = "events"
  resource_group_name    = azurerm_resource_group.rg.name
}

output "iothub_consumer_group_id" {
  value = azurerm_iothub_consumer_group.iothub_cg.id
}

# A Linux function app on a consumption plan, with a system-assigned identity and the Application
# Insights component it reports to. azurerm reads the app back through its config documents,
# publishing credentials and basic auth policies, and the component through its billing features;
# a plan after apply checks that both read back what was sent.
resource "azurerm_service_plan" "func" {
  name                = "floci-test-func-plan"
  resource_group_name = azurerm_resource_group.rg.name
  location            = azurerm_resource_group.rg.location
  os_type             = "Linux"
  sku_name            = "Y1"
}

resource "azurerm_application_insights" "appi" {
  name                 = "floci-test-appi"
  location             = azurerm_resource_group.rg.location
  resource_group_name  = azurerm_resource_group.rg.name
  application_type     = "web"
  daily_data_cap_in_gb = 5
}

resource "azurerm_monitor_action_group" "ops" {
  name                = "floci-test-ops"
  resource_group_name = azurerm_resource_group.rg.name
  short_name          = "flociops"

  email_receiver {
    name                    = "oncall"
    email_address           = "oncall@example.com"
    use_common_alert_schema = true
  }

  webhook_receiver {
    name        = "hook"
    service_uri = "https://example.com/hook"
  }

  tags = {
    purpose = "compat"
  }
}

resource "azurerm_monitor_metric_alert" "sa_transactions" {
  name                = "floci-test-sa-transactions"
  resource_group_name = azurerm_resource_group.rg.name
  scopes              = [azurerm_storage_account.sa.id]
  description         = "Storage account transactions above the threshold"
  severity            = 2
  frequency           = "PT5M"
  window_size         = "PT15M"

  criteria {
    metric_namespace = "Microsoft.Storage/storageAccounts"
    metric_name      = "Transactions"
    aggregation      = "Total"
    operator         = "GreaterThan"
    threshold        = 50

    dimension {
      name     = "ApiName"
      operator = "Include"
      values   = ["*"]
    }
  }

  action {
    action_group_id = azurerm_monitor_action_group.ops.id
  }

  tags = {
    purpose = "compat"
  }
}

resource "azurerm_linux_function_app" "func" {
  name                       = "floci-test-func"
  resource_group_name        = azurerm_resource_group.rg.name
  location                   = azurerm_resource_group.rg.location
  service_plan_id            = azurerm_service_plan.func.id
  storage_account_name       = azurerm_storage_account.sa.name
  storage_account_access_key = azurerm_storage_account.sa.primary_access_key

  app_settings = {
    FLOCI_TEST_MODE = "compat"
  }

  identity {
    type = "SystemAssigned"
  }

  site_config {
    application_insights_connection_string = azurerm_application_insights.appi.connection_string

    application_stack {
      python_version = "3.11"
    }
  }
}

# A system topic for the storage account's events, with a system-assigned identity: azurerm reads
# back its source, topic type, metric resource id and principal, and a plan after apply checks them.
resource "azurerm_eventgrid_system_topic" "st" {
  name                = "floci-test-systopic"
  resource_group_name = azurerm_resource_group.rg.name
  location            = azurerm_resource_group.rg.location
  source_resource_id  = azurerm_storage_account.sa.id
  topic_type          = "Microsoft.Storage.StorageAccounts"

  identity {
    type = "SystemAssigned"
  }
}

# An Event Hubs namespace with its network rule set: azurerm writes the rule set after the namespace, reads both
# back with the root rule's keys, and a plan after apply checks that all three read back what was sent.
resource "azurerm_eventhub_namespace" "eh" {
  name                = "floci-test-ehns"
  location            = azurerm_resource_group.rg.location
  resource_group_name = azurerm_resource_group.rg.name
  sku                 = "Standard"
  capacity            = 1

  network_rulesets {
    default_action                 = "Allow"
    public_network_access_enabled  = true
    trusted_service_access_enabled = false
  }
}

output "eventhub_namespace_connection_string" {
  value     = azurerm_eventhub_namespace.eh.default_primary_connection_string
  sensitive = true
}

# Two event hubs of the namespace: one with the retention in days, one with a retention description, which azurerm
# sends only when it changes. A consumer group and an authorization rule sit under the first.
resource "azurerm_eventhub" "eh" {
  name              = "floci-test-hub"
  namespace_id      = azurerm_eventhub_namespace.eh.id
  partition_count   = 2
  message_retention = var.eventhub_retention_days
}

resource "azurerm_eventhub" "eh_hours" {
  name            = "floci-test-hub-hours"
  namespace_id    = azurerm_eventhub_namespace.eh.id
  partition_count = 1

  retention_description {
    cleanup_policy          = "Delete"
    retention_time_in_hours = 7
  }
}

resource "azurerm_eventhub_consumer_group" "eh" {
  name                = "floci-test-group"
  namespace_name      = azurerm_eventhub_namespace.eh.name
  eventhub_name       = azurerm_eventhub.eh.name
  resource_group_name = azurerm_resource_group.rg.name
  user_metadata       = "floci"
}

resource "azurerm_eventhub_authorization_rule" "eh" {
  name                = "floci-test-sender"
  namespace_name      = azurerm_eventhub_namespace.eh.name
  eventhub_name       = azurerm_eventhub.eh.name
  resource_group_name = azurerm_resource_group.rg.name
  listen              = false
  send                = true
  manage              = false
}

variable "eventhub_retention_days" {
  type    = number
  default = 1
}

output "eventhub_sender_connection_string" {
  value     = azurerm_eventhub_authorization_rule.eh.primary_connection_string
  sensitive = true
}

# An event subscription on the system topic, delivering blob-created events to the storage queue. floci-az raises
# no events, so nothing is delivered; azurerm still writes it, reads it back (with getFullUrl, which answers 400 for
# a destination other than a WebHook) and a plan after apply checks it. The destination is the storage queue rather
# than the Service Bus topic because the Service Bus namespace is destroyed by an earlier test, which would take the
# subscription with it.
resource "azurerm_eventgrid_system_topic_event_subscription" "sts" {
  name                 = "floci-test-systopic-sub"
  system_topic         = azurerm_eventgrid_system_topic.st.name
  resource_group_name  = azurerm_resource_group.rg.name
  included_event_types = ["Microsoft.Storage.BlobCreated"]

  storage_queue_endpoint {
    storage_account_id = azurerm_storage_account.sa.id
    queue_name         = azurerm_storage_queue.sq.name
  }

  subject_filter {
    subject_begins_with = "/blobServices/default/containers/uploads/"
  }
}

# A Log Analytics workspace and a gallery solution on it. azurerm sends the solution's plan named after the solution
# type, and Azure answers it renamed after the type and the workspace; azurerm reads the type and the workspace name
# back from the solution's name, so a plan after apply checks both read back as sent.
resource "azurerm_log_analytics_workspace" "law" {
  name                = "floci-test-law"
  location            = azurerm_resource_group.rg.location
  resource_group_name = azurerm_resource_group.rg.name
  sku                 = "PerGB2018"
  retention_in_days   = 30
}

resource "azurerm_log_analytics_solution" "containers" {
  solution_name         = "ContainerInsights"
  location              = azurerm_resource_group.rg.location
  resource_group_name   = azurerm_resource_group.rg.name
  workspace_resource_id = azurerm_log_analytics_workspace.law.id
  workspace_name        = azurerm_log_analytics_workspace.law.name

  plan {
    publisher = "Microsoft"
    product   = "OMSGallery/ContainerInsights"
  }

  tags = {
    purpose = "compat"
  }
}

# A data factory with everything azurerm manages on it: a system-assigned identity, a global parameter, the managed
# virtual network, and an integration runtime of each kind. The self-hosted one exposes its registration keys.
resource "azurerm_data_factory" "adf" {
  name                            = "floci-test-adf"
  location                        = azurerm_resource_group.rg.location
  resource_group_name             = azurerm_resource_group.rg.name
  public_network_enabled          = false
  managed_virtual_network_enabled = true

  identity {
    type = "SystemAssigned"
  }

  global_parameter {
    name  = "environment"
    type  = "String"
    value = "test"
  }

  tags = {
    purpose = "compat"
  }
}

resource "azurerm_data_factory_integration_runtime_azure" "adf_azure" {
  name                    = "floci-test-ir-azure"
  data_factory_id         = azurerm_data_factory.adf.id
  location                = azurerm_resource_group.rg.location
  virtual_network_enabled = true
}

resource "azurerm_data_factory_integration_runtime_self_hosted" "adf_self_hosted" {
  name            = "floci-test-ir-self"
  data_factory_id = azurerm_data_factory.adf.id
}

output "data_factory_id" {
  value = azurerm_data_factory.adf.id
}

output "data_factory_runtime_key" {
  value     = azurerm_data_factory_integration_runtime_self_hosted.adf_self_hosted.primary_authorization_key
  sensitive = true
}

# A Recovery Services vault with its settings away from their defaults, and a VM backup policy of each type: a standard
# one (V1) with every retention, and an enhanced one (V2) that backs up several times a day.
resource "azurerm_recovery_services_vault" "rsv" {
  name                         = "floci-test-rsv"
  location                     = azurerm_resource_group.rg.location
  resource_group_name          = azurerm_resource_group.rg.name
  sku                          = "Standard"
  storage_mode_type            = "GeoRedundant"
  cross_region_restore_enabled = true
  immutability                 = "Unlocked"

  identity {
    type = "SystemAssigned"
  }

  monitoring {
    alerts_for_all_job_failures_enabled            = false
    alerts_for_critical_operation_failures_enabled = false
  }

  tags = {
    purpose = "compat"
  }
}

resource "azurerm_backup_policy_vm" "standard" {
  name                           = "floci-test-standard"
  resource_group_name            = azurerm_resource_group.rg.name
  recovery_vault_name            = azurerm_recovery_services_vault.rsv.name
  timezone                       = "Pacific Standard Time"
  instant_restore_retention_days = 3

  backup {
    frequency = "Daily"
    time      = "23:00"
  }

  retention_daily {
    count = 10
  }

  retention_weekly {
    count    = 42
    weekdays = ["Sunday", "Wednesday"]
  }

  retention_monthly {
    count    = 7
    weekdays = ["Sunday"]
    weeks    = ["First", "Last"]
  }

  retention_yearly {
    count             = 7
    months            = ["January"]
    days              = [1]
    include_last_days = true
  }
}

resource "azurerm_backup_policy_vm" "enhanced" {
  name                = "floci-test-enhanced"
  resource_group_name = azurerm_resource_group.rg.name
  recovery_vault_name = azurerm_recovery_services_vault.rsv.name
  policy_type         = "V2"

  backup {
    frequency     = "Hourly"
    time          = "08:00"
    hour_interval = 4
    hour_duration = 12
  }

  retention_daily {
    count = 14
  }
}

output "recovery_services_vault_id" {
  value = azurerm_recovery_services_vault.rsv.id
}

# A vault that protects the virtual machine with one of its data disks, and a policy for the SQL Server databases in a
# machine. It is another vault than the one above, whose immutability does not let go of a protected machine.
resource "azurerm_recovery_services_vault" "vms" {
  name                = "floci-test-rsv-vms"
  location            = azurerm_resource_group.rg.location
  resource_group_name = azurerm_resource_group.rg.name
  sku                 = "Standard"
}

resource "azurerm_backup_policy_vm" "vms" {
  name                = "floci-test-vms"
  resource_group_name = azurerm_resource_group.rg.name
  recovery_vault_name = azurerm_recovery_services_vault.vms.name

  backup {
    frequency = "Daily"
    time      = "23:00"
  }

  retention_daily {
    count = 10
  }
}

resource "azurerm_backup_protected_vm" "vm" {
  resource_group_name = azurerm_resource_group.rg.name
  recovery_vault_name = azurerm_recovery_services_vault.vms.name
  source_vm_id        = azurerm_linux_virtual_machine.vm.id
  backup_policy_id    = azurerm_backup_policy_vm.vms.id
  include_disk_luns   = [azurerm_virtual_machine_data_disk_attachment.data.lun]
}

resource "azurerm_backup_policy_vm_workload" "sql" {
  name                = "floci-test-sql"
  resource_group_name = azurerm_resource_group.rg.name
  recovery_vault_name = azurerm_recovery_services_vault.vms.name
  workload_type       = "SQLDataBase"

  settings {
    time_zone           = "UTC"
    compression_enabled = true
  }

  protection_policy {
    policy_type = "Full"

    backup {
      frequency = "Weekly"
      time      = "15:00"
      weekdays  = ["Sunday"]
    }

    retention_weekly {
      count    = 8
      weekdays = ["Sunday"]
    }

    retention_monthly {
      format_type = "Weekly"
      count       = 10
      weekdays    = ["Sunday"]
      weeks       = ["First"]
    }
  }

  protection_policy {
    policy_type = "Differential"

    backup {
      frequency = "Weekly"
      time      = "15:00"
      weekdays  = ["Wednesday"]
    }

    simple_retention {
      count = 20
    }
  }

  protection_policy {
    policy_type = "Log"

    backup {
      frequency_in_minutes = 15
    }

    simple_retention {
      count = 8
    }
  }
}

output "backup_protected_vm_id" {
  value = azurerm_backup_protected_vm.vm.id
}
