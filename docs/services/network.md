# Azure Virtual Network

Compatible with ARM-speaking clients, Terraform's AzureRM provider, and OpenTofu resources that provision basic `Microsoft.Network` dependencies for local VM workflows.

> **No Docker required.** Network is an in-process ARM control-plane emulator. It stores resource state and returns Azure-shaped responses, but it does not create real routing, packet isolation, firewall enforcement, or IP allocation.

---

## Features

- **Virtual networks**: CreateOrUpdate, Get, Delete, and List by resource group
- **Subnets**: CreateOrUpdate, Get, Delete, and List under a virtual network. Subnets a VNet PUT names
  inline in `properties.subnets` are stored as child subnets, and a later VNet PUT whose list leaves
  one out removes it. A VNet PUT without `subnets` keeps the existing ones. A subnet written on its own
  shows in its VNet's `properties.subnets`
- **Network interfaces**: CreateOrUpdate, Get, Delete, and List by resource group
- **Public IP addresses**: CreateOrUpdate, Get, Delete, and List by resource group
- **Public IP prefixes**: CreateOrUpdate, Get, Delete, UpdateTags and List, with a `prefixLength` of 28 to 31
  (124 to 127 for IPv6) that cannot change and a synthesized `ipPrefix`
- **NAT gateways**: CreateOrUpdate, Get, Delete, UpdateTags and List for the `Standard` and `StandardV2`
  SKUs; see [NAT gateways](#nat-gateways)
- **Network security groups**: CreateOrUpdate, Get, Delete, and List by resource group; inline and standalone `securityRules` (child endpoint) with synthesized rule IDs, plus the six real-Azure `defaultSecurityRules`
- **Load balancers**: CreateOrUpdate, Get, Delete, and List; top-level `sku` round-trips, frontend IP configurations get synthesized IDs and private IPs, and `backendAddressPools` are manageable through the dedicated child endpoint (`azurerm_lb_backend_address_pool`)
- **Application gateways**: CreateOrUpdate, Get, Delete, and List; child sub-resources (listeners, ports, pools, routing rules, …) echo with well-formed ARM IDs (synthesized when absent) and the gateway reports `operationalState = "Running"`
- **Private DNS zones**: CreateOrUpdate, Get, Delete, and List, with record sets (A, AAAA, CNAME, MX, PTR, SOA, SRV, TXT); a default SOA record set is seeded on creation, record/link counts are tracked, and ETag (`If-Match` / `If-None-Match`) concurrency is enforced
- **Private DNS virtual network links**: CreateOrUpdate, Get, Delete, and List under a private DNS zone; links report `virtualNetworkLinkState = "Completed"`
- **Private endpoints**: CreateOrUpdate, Get, Delete, and List; `privateLinkServiceConnections` are auto-approved, a backing network interface with a synthesized private IP is created, and nested `privateDnsZoneGroups` are supported
- **Private link services**: CreateOrUpdate, Get, Delete, and List, with a synthesized `alias`
- **Terraform/OpenTofu compatibility**: supports the Network resources needed by `azurerm_linux_virtual_machine`, `azurerm_private_dns_zone`, `azurerm_private_dns_zone_virtual_network_link`, `azurerm_private_endpoint`, `azurerm_network_security_group` / `azurerm_network_security_rule`, `azurerm_lb` (+ backend pool, probe, rule), `azurerm_nat_gateway` (+ public IP, prefix and subnet associations), `azurerm_public_ip_prefix`, and `azurerm_application_gateway`
- **Resource group listing**: Network resources appear in ARM resource group resource listings

Created resources return `properties.provisioningState = "Succeeded"`. NICs synthesize a dynamic private IP (`10.0.0.4`) when no private IP is supplied, and public IP resources synthesize a dynamic public IP (`20.0.0.4`) when no address is supplied. A public IP with `dnsSettings.domainNameLabel` returns `dnsSettings.fqdn` as `{label}.{location}.cloudapp.azure.com`, as Azure does (the public cloud's zone stands in for the national clouds). With `domainNameLabelScope` the name is `{label}.{hash}.{location}.sysgen.cloudapp.azure.com`: `TenantReuse`, `SubscriptionReuse` and `ResourceGroupReuse` share one 16-letter hash per label within the tenant, subscription or resource group, and `NoReuse` gives each public IP its own, kept across updates. Creating a private endpoint likewise synthesizes a backing network interface with a `10.0.0.4` private IP.

### NAT gateways

An association is written on one side and shows on both, as on Azure: a gateway's `publicIpAddresses` and
`publicIpPrefixes` (and their `V6` lists) give each public IP and prefix a `natGateway`, and a subnet's
`natGateway` gives the gateway its `subnets`. The read-only side is worked out on every read, so it follows a
subnet or VNet that is rewritten or deleted.

These refusals, with Azure's status, code and message, always apply:

- a gateway without a location or a SKU, an idle timeout outside 4 to 120 minutes, and a change of SKU,
  location or zones
- a `Standard` gateway with more than one zone, and a `StandardV2` gateway with exactly one (it may name none,
  or several)
- a public IP or prefix that does not exist, that another gateway uses, or whose SKU is not the gateway's;
  a `Standard` gateway also refuses IPv6, and a `StandardV2` gateway an address in the list of the other version
- a `Basic` public IP (the code and message are inferred: Azure no longer creates these)
- more than 16 addresses of one IP version on a gateway, those of its prefixes included
- a `Standard` gateway that names a public IP or prefix of another subscription
- a PUT that changes the SKU or IP version of a public IP, whether a gateway uses it or not, except from `Basic`
  to `Standard`. A PUT without a SKU means `Basic`. Azure also lets a public IP that was upgraded from `Basic` go
  back; floci-az does not
- a prefix without a SKU, and a change of a prefix's SKU or length
- a subnet that names a missing gateway, is the `GatewaySubnet`, or is in another VNet than the gateway's other
  subnets
- deleting a gateway a subnet uses, or a public IP or prefix a gateway uses. Azure answers these with `400`, and
  so does floci-az; with `resource-group-delete` they also keep a resource group whose gateway a subnet in
  another group uses

The gateway's and prefix's `etag` changes with their content, associations included, and a PUT honours
`If-Match`.

---

## Endpoints

All operations use ARM paths:

```text
GET    /subscriptions/{sub}/resourceGroups/{rg}/providers/Microsoft.Network/virtualNetworks
PUT    /subscriptions/{sub}/resourceGroups/{rg}/providers/Microsoft.Network/virtualNetworks/{name}
GET    /subscriptions/{sub}/resourceGroups/{rg}/providers/Microsoft.Network/virtualNetworks/{name}
DELETE /subscriptions/{sub}/resourceGroups/{rg}/providers/Microsoft.Network/virtualNetworks/{name}

GET    /subscriptions/{sub}/resourceGroups/{rg}/providers/Microsoft.Network/virtualNetworks/{vnet}/subnets
PUT    /subscriptions/{sub}/resourceGroups/{rg}/providers/Microsoft.Network/virtualNetworks/{vnet}/subnets/{name}
GET    /subscriptions/{sub}/resourceGroups/{rg}/providers/Microsoft.Network/virtualNetworks/{vnet}/subnets/{name}
DELETE /subscriptions/{sub}/resourceGroups/{rg}/providers/Microsoft.Network/virtualNetworks/{vnet}/subnets/{name}

PUT    /subscriptions/{sub}/resourceGroups/{rg}/providers/Microsoft.Network/networkInterfaces/{name}
GET    /subscriptions/{sub}/resourceGroups/{rg}/providers/Microsoft.Network/networkInterfaces/{name}
DELETE /subscriptions/{sub}/resourceGroups/{rg}/providers/Microsoft.Network/networkInterfaces/{name}

PUT    /subscriptions/{sub}/resourceGroups/{rg}/providers/Microsoft.Network/publicIPAddresses/{name}
GET    /subscriptions/{sub}/resourceGroups/{rg}/providers/Microsoft.Network/publicIPAddresses/{name}
DELETE /subscriptions/{sub}/resourceGroups/{rg}/providers/Microsoft.Network/publicIPAddresses/{name}

GET    /subscriptions/{sub}/resourceGroups/{rg}/providers/Microsoft.Network/publicIPPrefixes
PUT    /subscriptions/{sub}/resourceGroups/{rg}/providers/Microsoft.Network/publicIPPrefixes/{name}
GET    /subscriptions/{sub}/resourceGroups/{rg}/providers/Microsoft.Network/publicIPPrefixes/{name}
PATCH  /subscriptions/{sub}/resourceGroups/{rg}/providers/Microsoft.Network/publicIPPrefixes/{name}
DELETE /subscriptions/{sub}/resourceGroups/{rg}/providers/Microsoft.Network/publicIPPrefixes/{name}

GET    /subscriptions/{sub}/resourceGroups/{rg}/providers/Microsoft.Network/natGateways
PUT    /subscriptions/{sub}/resourceGroups/{rg}/providers/Microsoft.Network/natGateways/{name}
GET    /subscriptions/{sub}/resourceGroups/{rg}/providers/Microsoft.Network/natGateways/{name}
PATCH  /subscriptions/{sub}/resourceGroups/{rg}/providers/Microsoft.Network/natGateways/{name}
DELETE /subscriptions/{sub}/resourceGroups/{rg}/providers/Microsoft.Network/natGateways/{name}

PUT    /subscriptions/{sub}/resourceGroups/{rg}/providers/Microsoft.Network/networkSecurityGroups/{name}
GET    /subscriptions/{sub}/resourceGroups/{rg}/providers/Microsoft.Network/networkSecurityGroups/{name}
DELETE /subscriptions/{sub}/resourceGroups/{rg}/providers/Microsoft.Network/networkSecurityGroups/{name}

PUT    /subscriptions/{sub}/resourceGroups/{rg}/providers/Microsoft.Network/privateDnsZones/{zone}
GET    /subscriptions/{sub}/resourceGroups/{rg}/providers/Microsoft.Network/privateDnsZones/{zone}
DELETE /subscriptions/{sub}/resourceGroups/{rg}/providers/Microsoft.Network/privateDnsZones/{zone}
PUT    /subscriptions/{sub}/resourceGroups/{rg}/providers/Microsoft.Network/privateDnsZones/{zone}/{recordType}/{record}
GET    /subscriptions/{sub}/resourceGroups/{rg}/providers/Microsoft.Network/privateDnsZones/{zone}/recordsets
PUT    /subscriptions/{sub}/resourceGroups/{rg}/providers/Microsoft.Network/privateDnsZones/{zone}/virtualNetworkLinks/{name}
GET    /subscriptions/{sub}/resourceGroups/{rg}/providers/Microsoft.Network/privateDnsZones/{zone}/virtualNetworkLinks/{name}
DELETE /subscriptions/{sub}/resourceGroups/{rg}/providers/Microsoft.Network/privateDnsZones/{zone}/virtualNetworkLinks/{name}

PUT    /subscriptions/{sub}/resourceGroups/{rg}/providers/Microsoft.Network/privateEndpoints/{name}
GET    /subscriptions/{sub}/resourceGroups/{rg}/providers/Microsoft.Network/privateEndpoints/{name}
DELETE /subscriptions/{sub}/resourceGroups/{rg}/providers/Microsoft.Network/privateEndpoints/{name}
PUT    /subscriptions/{sub}/resourceGroups/{rg}/providers/Microsoft.Network/privateEndpoints/{pe}/privateDnsZoneGroups/{name}
GET    /subscriptions/{sub}/resourceGroups/{rg}/providers/Microsoft.Network/privateEndpoints/{pe}/privateDnsZoneGroups/{name}
DELETE /subscriptions/{sub}/resourceGroups/{rg}/providers/Microsoft.Network/privateEndpoints/{pe}/privateDnsZoneGroups/{name}

PUT    /subscriptions/{sub}/resourceGroups/{rg}/providers/Microsoft.Network/privateLinkServices/{name}
GET    /subscriptions/{sub}/resourceGroups/{rg}/providers/Microsoft.Network/privateLinkServices/{name}
DELETE /subscriptions/{sub}/resourceGroups/{rg}/providers/Microsoft.Network/privateLinkServices/{name}
```

---

## Terraform And OpenTofu

The compatibility suites exercise Network through the same local emulator path used in CI:

```bash
make test-terraform-compat
make test-opentofu-compat
```

If port `4577` is already in use, run the suites against another emulator port:

```bash
make PORT=4578 test-terraform
make PORT=4578 test-opentofu
```

The Network coverage lives in:

- `compatibility-tests/compat-terraform`
- `compatibility-tests/compat-opentofu`

The current Network scope is enough for Terraform/OpenTofu to create and destroy a resource group with VNet, subnet, NIC, public IP, NSG, a VM that references the NIC, and a Private Link stack (private DNS zone + virtual network link + private endpoint with a private DNS zone group).

---

## Configuration

```yaml
floci-az:
  services:
    network:
      enabled: true       # Microsoft.Network: VNet, subnets, NIC, public IP, NSG, and DNS zones
    arm:
      enabled: true       # central management plane; disabling it turns OFF all ARM-based services
```

| Environment Variable | Default | Description |
|---|---|---|
| `FLOCI_AZ_SERVICES_NETWORK_ENABLED` | `true` | Enable/disable all of Microsoft.Network (VNet, subnets, NIC, public IP, NSG, **and DNS zones**). When disabled, `/providers/Microsoft.Network/...` calls return `404 ResourceNotFound`; the rest of ARM keeps working. |
| `FLOCI_AZ_SERVICES_ARM_ENABLED` | `true` | Enable/disable the ARM management plane itself (`/providers`, `/subscriptions`, resource groups). **Disabling it turns off every ARM-based service** (vm, aks, sql, redis, acr, servicebus, apim, monitor, network, storage/keyvault ARM): use only to fully shut down the management plane. |

## Scope And Limitations

- No real L2/L3 networking, routing, peering, DNS, packet forwarding, or service endpoints
- No NSG rule enforcement; NSG resources (including default rules) are stored as ARM state only
- No route tables, and a NAT gateway is ARM state only: no address is translated, and a public IP created from a prefix is not listed on it; load balancers and application gateways are ARM-state synthesis only: no traffic is balanced or routed
- Private endpoints and private DNS zones are ARM-state only: a backing NIC with a synthesized `10.0.0.4` is created and connections are auto-approved, but there is no real private-link traffic, name registration, or DNS resolution against the private zone records
- No real IP address management; default private and public IPs are synthesized for SDK and provider compatibility
- Deletes are state-only; deleting a VNet also removes its child subnets from the store

## Storage

Network resources live in the `network` store, which follows the global `floci-az.storage.mode`, so in a
persistent mode they survive a restart. Resource ids compare case-insensitively, as in Azure: a request whose
path differs only in case addresses the same resource, and responses keep the casing of its first `PUT`.

The goal is API parity for local provisioning workflows, especially SDK, Azure CLI, Terraform, and OpenTofu flows that need Network dependencies before creating other Azure resources.
