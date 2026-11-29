# Service Bus under azurerm 4.x, which pins Microsoft.ServiceBus 2024-01-01 and makes several fields
# Optional with defaults it sends and compares, where 3.x (the provider the rest of this suite runs)
# has them Optional+Computed. Kept apart from ../main.tf so the main suite stays on 3.x.
#
# App Service plans (Microsoft.Web/serverFarms) also run here, so the plan-after-apply check covers
# azurerm_service_plan under the provider version most new configurations use. MySQL flexible server runs
# here for the same reason.

terraform {
  required_providers {
    azurerm = {
      source  = "hashicorp/azurerm"
      version = "~> 4.0"
    }
  }
}

variable "subscription_id" {
  type    = string
  default = "00000000-0000-0000-0000-000000000001"
}

variable "tenant_id" {
  type    = string
  default = "00000000-0000-0000-0000-000000000002"
}

variable "metadata_host" {
  type    = string
  default = "localhost:4577"
}

provider "azurerm" {
  features {}
  use_cli                         = false
  resource_provider_registrations = "none"

  environment   = "stack"
  metadata_host = var.metadata_host

  subscription_id = var.subscription_id
  tenant_id       = var.tenant_id
  client_id       = "11111111-1111-1111-1111-111111111111"
  client_secret   = "floci-az-dev-secret"
}

resource "azurerm_resource_group" "sb4" {
  name     = "floci-test-sb4-rg"
  location = "eastus"
}

resource "azurerm_servicebus_namespace" "sb4" {
  name                = "floci-test-sb4ns"
  location            = azurerm_resource_group.sb4.location
  resource_group_name = azurerm_resource_group.sb4.name
  sku                 = "Standard"
}

resource "azurerm_servicebus_queue" "sb4" {
  name         = "floci-test-sb4-queue"
  namespace_id = azurerm_servicebus_namespace.sb4.id
}

# default_message_ttl defaults to the unbounded P10675199DT2H48M5.4775807S in 4.x.
resource "azurerm_servicebus_topic" "sb4" {
  name         = "floci-test-sb4-topic"
  namespace_id = azurerm_servicebus_namespace.sb4.id
}

# batched_operations_enabled has no default in 4.x, so it is sent false and compared.
resource "azurerm_servicebus_subscription" "sb4" {
  name                = "floci-test-sb4-sub"
  topic_id            = azurerm_servicebus_topic.sb4.id
  max_delivery_count  = 5
  auto_delete_on_idle = "PT1H"
}

# On a Premium namespace azurerm lists the geo-disaster recovery aliases after writing a rule.
resource "azurerm_servicebus_namespace" "sb4_premium" {
  name                         = "floci-test-sb4prem"
  location                     = azurerm_resource_group.sb4.location
  resource_group_name          = azurerm_resource_group.sb4.name
  sku                          = "Premium"
  capacity                     = 1
  premium_messaging_partitions = 1
}

resource "azurerm_servicebus_namespace_authorization_rule" "sb4_premium" {
  name         = "floci-test-sb4-rule"
  namespace_id = azurerm_servicebus_namespace.sb4_premium.id
  listen       = true
  send         = true
}

resource "azurerm_resource_group" "web4" {
  name     = "floci-test-web4-rg"
  location = "eastus"
}

resource "azurerm_service_plan" "consumption" {
  name                = "floci-test-plan-y1"
  resource_group_name = azurerm_resource_group.web4.name
  location            = azurerm_resource_group.web4.location
  os_type             = "Linux"
  sku_name            = "Y1"
}

resource "azurerm_service_plan" "elastic" {
  name                         = "floci-test-plan-ep1"
  resource_group_name          = azurerm_resource_group.web4.name
  location                     = azurerm_resource_group.web4.location
  os_type                      = "Linux"
  sku_name                     = "EP1"
  maximum_elastic_worker_count = 3
}

# azurerm dereferences storage.autoGrow, autoIoScaling and logOnDisk on every read, so a server answered without
# them crashes the provider. The non-default values check that each one is stored.
resource "azurerm_mysql_flexible_server" "mysql4" {
  name                   = "floci-test-mysql4"
  resource_group_name    = azurerm_resource_group.sb4.name
  location               = azurerm_resource_group.sb4.location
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
