# Service Bus under azurerm 4.x, which pins Microsoft.ServiceBus 2024-01-01 and makes several fields
# Optional with defaults it sends and compares, where 3.x (the provider the rest of this suite runs)
# has them Optional+Computed. Kept apart from ../main.tf so the main suite stays on 3.x.
#
# App Service plans (Microsoft.Web/serverFarms), a container web app and its deployment slots, a Node web app zip
# deployed through its Kudu host and one that runs from a package URL also run here, so the plan-after-apply check
# covers azurerm_service_plan, azurerm_linux_web_app, azurerm_linux_web_app_slot and azurerm_web_app_active_slot under
# the provider version most new configurations use. MySQL flexible server runs here for the same reason.

terraform {
  required_providers {
    azurerm = {
      source  = "hashicorp/azurerm"
      version = "~> 4.0"
    }
    archive = {
      source  = "hashicorp/archive"
      version = "~> 2.0"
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

# A Linux web app running a container image (Microsoft.Web/sites with linuxFxVersion DOCKER|<image>). With
# app-service.mocked=false the emulator runs the image on the site's hostname, which the bats suite calls.
resource "azurerm_service_plan" "web4" {
  name                = "floci-test-plan-b1"
  resource_group_name = azurerm_resource_group.web4.name
  location            = azurerm_resource_group.web4.location
  os_type             = "Linux"
  sku_name            = "B1"
}

resource "azurerm_linux_web_app" "web4" {
  name                = "floci-test-web4"
  resource_group_name = azurerm_resource_group.web4.name
  location            = azurerm_resource_group.web4.location
  service_plan_id     = azurerm_service_plan.web4.id

  site_config {
    always_on        = false
    app_command_line = "-listen=:5678 -text=hello-from-floci-test-web4"

    application_stack {
      docker_image_name   = "hashicorp/http-echo:latest"
      docker_registry_url = "https://index.docker.io"
    }
  }

  app_settings = {
    WEBSITES_PORT = "5678"
  }

  connection_string {
    name  = "orders"
    type  = "SQLAzure"
    value = "Server=floci-test;Database=orders"
  }
}

output "web4_default_hostname" {
  value = azurerm_linux_web_app.web4.default_hostname
}

# A deployment slot of the container web app (Microsoft.Web/sites/slots), which runs on its own host,
# floci-test-web4-staging.azurewebsites.net, with its own settings.
resource "azurerm_linux_web_app_slot" "web4_staging" {
  name           = "staging"
  app_service_id = azurerm_linux_web_app.web4.id

  site_config {
    always_on        = false
    app_command_line = "-listen=:5678 -text=hello-from-floci-test-web4-staging"

    application_stack {
      docker_image_name   = "hashicorp/http-echo:latest"
      docker_registry_url = "https://index.docker.io"
    }
  }

  app_settings = {
    WEBSITES_PORT = "5678"
  }
}

output "web4_staging_default_hostname" {
  value = azurerm_linux_web_app_slot.web4_staging.default_hostname
}

# A site whose blue slot azurerm_web_app_active_slot swaps into production (sites/slotsswap): azurerm polls the site
# until its slotSwapStatus names the slot. A swap moves each side's siteConfig to the other, as in Azure, so both sides
# ignore it, as azurerm's docs advise for an active slot.
resource "azurerm_linux_web_app" "swap4" {
  name                = "floci-test-swap4"
  resource_group_name = azurerm_resource_group.web4.name
  location            = azurerm_resource_group.web4.location
  service_plan_id     = azurerm_service_plan.web4.id

  site_config {
    always_on        = false
    app_command_line = "-listen=:5678 -text=hello-from-floci-test-swap4-production"

    application_stack {
      docker_image_name   = "hashicorp/http-echo:latest"
      docker_registry_url = "https://index.docker.io"
    }
  }

  app_settings = {
    WEBSITES_PORT = "5678"
  }

  lifecycle {
    ignore_changes = [site_config]
  }
}

resource "azurerm_linux_web_app_slot" "swap4_blue" {
  name           = "blue"
  app_service_id = azurerm_linux_web_app.swap4.id

  site_config {
    always_on        = false
    app_command_line = "-listen=:5678 -text=hello-from-floci-test-swap4-blue"

    application_stack {
      docker_image_name   = "hashicorp/http-echo:latest"
      docker_registry_url = "https://index.docker.io"
    }
  }

  app_settings = {
    WEBSITES_PORT = "5678"
  }

  lifecycle {
    ignore_changes = [site_config]
  }
}

resource "azurerm_web_app_active_slot" "swap4" {
  slot_id = azurerm_linux_web_app_slot.swap4_blue.id
}

# A Node web app whose package azurerm deploys through the site's Kudu host (zip_deploy_file): it finds the host in
# hostNameSslStates, authenticates with the site's publishing credentials, posts /api/zipdeploy and polls
# /api/deployments/latest. The bats suite then calls the site, which runs the package's start script.
data "archive_file" "node4" {
  type        = "zip"
  output_path = "/tmp/floci-test-node4.zip"

  source {
    filename = "package.json"
    content  = jsonencode({ name = "floci-test-node4", version = "1.0.0", scripts = { start = "node server.js" } })
  }

  source {
    filename = "server.js"
    content  = <<-EOT
      require('http').createServer((req, res) => {
        res.end('hello-from-floci-test-node4 ' + process.env.GREETING);
      }).listen(process.env.PORT);
    EOT
  }
}

resource "azurerm_linux_web_app" "node4" {
  name                = "floci-test-node4"
  resource_group_name = azurerm_resource_group.web4.name
  location            = azurerm_resource_group.web4.location
  service_plan_id     = azurerm_service_plan.web4.id
  zip_deploy_file     = data.archive_file.node4.output_path

  site_config {
    always_on = false

    application_stack {
      node_version = "20-lts"
    }
  }

  app_settings = {
    GREETING                       = "from-zip-deploy"
    SCM_DO_BUILD_DURING_DEPLOYMENT = "true"
  }
}

output "node4_default_hostname" {
  value = azurerm_linux_web_app.node4.default_hostname
}

# A Node web app that runs from a package URL (WEBSITE_RUN_FROM_PACKAGE): the zip is a blob with a SAS, as an
# Azure pipeline publishes one, which the emulator reads in-process when the site's container starts.
resource "azurerm_storage_account" "pkg4" {
  name                     = "flocitestpkg4"
  resource_group_name      = azurerm_resource_group.web4.name
  location                 = azurerm_resource_group.web4.location
  account_tier             = "Standard"
  account_replication_type = "LRS"
}

resource "azurerm_storage_container" "pkg4" {
  name                  = "packages"
  storage_account_id    = azurerm_storage_account.pkg4.id
  container_access_type = "private"
}

data "archive_file" "pkg4" {
  type        = "zip"
  output_path = "/tmp/floci-test-pkg4.zip"

  source {
    filename = "server.js"
    content  = <<-EOT
      require('http').createServer((req, res) => {
        res.end('hello-from-floci-test-pkg4');
      }).listen(process.env.PORT);
    EOT
  }
}

resource "azurerm_storage_blob" "pkg4" {
  name                   = "pkg4.zip"
  storage_account_name   = azurerm_storage_account.pkg4.name
  storage_container_name = azurerm_storage_container.pkg4.name
  type                   = "Block"
  source                 = data.archive_file.pkg4.output_path
  content_md5            = data.archive_file.pkg4.output_md5
}

data "azurerm_storage_account_blob_container_sas" "pkg4" {
  connection_string = azurerm_storage_account.pkg4.primary_connection_string
  container_name    = azurerm_storage_container.pkg4.name
  https_only        = true
  start             = "2026-01-01T00:00:00Z"
  expiry            = "2036-01-01T00:00:00Z"

  permissions {
    read   = true
    add    = false
    create = false
    write  = false
    delete = false
    list   = false
  }
}

resource "azurerm_linux_web_app" "pkg4" {
  name                = "floci-test-pkg4"
  resource_group_name = azurerm_resource_group.web4.name
  location            = azurerm_resource_group.web4.location
  service_plan_id     = azurerm_service_plan.web4.id

  site_config {
    always_on = false

    application_stack {
      node_version = "20-lts"
    }
  }

  app_settings = {
    WEBSITE_RUN_FROM_PACKAGE = "${azurerm_storage_blob.pkg4.url}${data.azurerm_storage_account_blob_container_sas.pkg4.sas}"
  }
}

output "pkg4_default_hostname" {
  value = azurerm_linux_web_app.pkg4.default_hostname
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

# Azure OpenAI (Microsoft.CognitiveServices 2026-03-01 under azurerm 4.x): an account with a custom subdomain, whose
# endpoint and key an application reads, and a model deployment on it. azurerm purges the soft-deleted account on
# destroy (purge_soft_delete_on_destroy defaults to true), so the destroy goes through DeletedAccounts_Purge.
resource "azurerm_resource_group" "aoai4" {
  name     = "floci-test-aoai4-rg"
  location = "eastus"
}

resource "azurerm_cognitive_account" "aoai4" {
  name                  = "floci-test-aoai4"
  resource_group_name   = azurerm_resource_group.aoai4.name
  location              = azurerm_resource_group.aoai4.location
  kind                  = "OpenAI"
  sku_name              = "S0"
  custom_subdomain_name = "floci-test-aoai4"
  tags                  = { env = "floci-test" }
}

resource "azurerm_cognitive_deployment" "aoai4" {
  name                 = "chat"
  cognitive_account_id = azurerm_cognitive_account.aoai4.id

  model {
    format  = "OpenAI"
    name    = "gpt-4o-mini"
    version = "2024-07-18"
  }

  sku {
    name     = "Standard"
    capacity = 1
  }
}

output "aoai4_endpoint" {
  value = azurerm_cognitive_account.aoai4.endpoint
}

output "aoai4_primary_access_key" {
  value     = azurerm_cognitive_account.aoai4.primary_access_key
  sensitive = true
}
