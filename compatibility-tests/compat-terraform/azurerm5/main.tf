# Storage accounts under azurerm 5.x. From 5.4.0 the provider reads the account's
# accountMigrations/default after every create, update and refresh, and fails the
# resource on anything but a 200 (#814). Kept apart from ../main.tf so the main
# suite stays on 3.x.

terraform {
  required_providers {
    azurerm = {
      source  = "hashicorp/azurerm"
      version = "5.15.0"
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

resource "azurerm_resource_group" "st5" {
  name     = "floci-test-st5-rg"
  location = "eastus"
}

resource "azurerm_storage_account" "st5" {
  name                     = "flocitestst5"
  resource_group_name      = azurerm_resource_group.st5.name
  location                 = azurerm_resource_group.st5.location
  account_tier             = "Standard"
  account_replication_type = "LRS"
}
