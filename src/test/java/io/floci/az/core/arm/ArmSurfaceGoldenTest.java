package io.floci.az.core.arm;

import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;

import java.util.Comparator;
import java.util.List;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Every ARM resource type floci-az declares, with its scope, location policy and lane, as a literal table, so a
 * descriptor change shows up in review as a change here. Add a row with a new type; never regenerate the table
 * to make a failure go away without reading what moved.
 */
@QuarkusTest
class ArmSurfaceGoldenTest {

    private static final String GOLDEN = """
        Microsoft.ApiManagement/service                                                RESOURCE_GROUP  REQUIRED  PROVIDER_SERVICE
        Microsoft.ApiManagement/service/apis                                           RESOURCE_GROUP  OPTIONAL  PROVIDER_SERVICE
        Microsoft.ApiManagement/service/apis/operations                                RESOURCE_GROUP  OPTIONAL  PROVIDER_SERVICE
        Microsoft.ApiManagement/service/apis/operations/policies                       RESOURCE_GROUP  OPTIONAL  PROVIDER_SERVICE
        Microsoft.ApiManagement/service/apis/policies                                  RESOURCE_GROUP  OPTIONAL  PROVIDER_SERVICE
        Microsoft.ApiManagement/service/backends                                       RESOURCE_GROUP  OPTIONAL  PROVIDER_SERVICE
        Microsoft.ApiManagement/service/namedValues                                    RESOURCE_GROUP  OPTIONAL  PROVIDER_SERVICE
        Microsoft.ApiManagement/service/policies                                       RESOURCE_GROUP  OPTIONAL  PROVIDER_SERVICE
        Microsoft.ApiManagement/service/products                                       RESOURCE_GROUP  OPTIONAL  PROVIDER_SERVICE
        Microsoft.ApiManagement/service/products/apis                                  RESOURCE_GROUP  OPTIONAL  PROVIDER_SERVICE
        Microsoft.ApiManagement/service/products/policies                              RESOURCE_GROUP  OPTIONAL  PROVIDER_SERVICE
        Microsoft.ApiManagement/service/subscriptions                                  RESOURCE_GROUP  OPTIONAL  PROVIDER_SERVICE
        Microsoft.App/containerApps                                                    RESOURCE_GROUP  REQUIRED  FILTER
        Microsoft.App/containerApps/revisions                                          RESOURCE_GROUP  OPTIONAL  FILTER
        Microsoft.App/managedEnvironments                                              RESOURCE_GROUP  REQUIRED  FILTER
        Microsoft.App/managedEnvironments/storages                                     RESOURCE_GROUP  OPTIONAL  FILTER
        Microsoft.Authorization/policyAssignments                                      EXTENSION       OPTIONAL  FILTER
        Microsoft.Authorization/policyDefinitions                                      SUBSCRIPTION    NONE      FILTER
        Microsoft.Authorization/policyExemptions                                       EXTENSION       OPTIONAL  FILTER
        Microsoft.Authorization/policySetDefinitions                                   SUBSCRIPTION    NONE      FILTER
        Microsoft.Authorization/roleAssignments                                        EXTENSION       NONE      FILTER
        Microsoft.Authorization/roleDefinitions                                        EXTENSION       NONE      FILTER
        Microsoft.BotService/botServices                                                RESOURCE_GROUP  GLOBAL    FILTER
        Microsoft.BotService/botServices/channels                                       RESOURCE_GROUP  OPTIONAL  FILTER
        Microsoft.Cache/redis                                                          RESOURCE_GROUP  REQUIRED  FILTER
        Microsoft.CognitiveServices/accounts                                           RESOURCE_GROUP  REQUIRED  PROVIDER_SERVICE
        Microsoft.CognitiveServices/accounts/deployments                               RESOURCE_GROUP  OPTIONAL  PROVIDER_SERVICE
        Microsoft.Communication/communicationServices                                  RESOURCE_GROUP  GLOBAL    FILTER
        Microsoft.Communication/emailServices                                          RESOURCE_GROUP  GLOBAL    FILTER
        Microsoft.Communication/emailServices/domains                                  RESOURCE_GROUP  OPTIONAL  FILTER
        Microsoft.Compute/diskEncryptionSets                                           RESOURCE_GROUP  REQUIRED  FILTER
        Microsoft.Compute/disks                                                        RESOURCE_GROUP  REQUIRED  FILTER
        Microsoft.Compute/virtualMachines                                              RESOURCE_GROUP  REQUIRED  FILTER
        Microsoft.Compute/virtualMachines/extensions                                   RESOURCE_GROUP  OPTIONAL  FILTER
        Microsoft.ContainerInstance/containerGroups                                    RESOURCE_GROUP  REQUIRED  FILTER
        Microsoft.ContainerRegistry/registries                                         RESOURCE_GROUP  REQUIRED  FILTER
        Microsoft.ContainerRegistry/registries/replications                            RESOURCE_GROUP  OPTIONAL  FILTER
        Microsoft.ContainerService/managedClusters                                     RESOURCE_GROUP  REQUIRED  FILTER
        Microsoft.ContainerService/managedClusters/agentPools                          RESOURCE_GROUP  OPTIONAL  FILTER
        Microsoft.DataFactory/factories                                                RESOURCE_GROUP  REQUIRED  FILTER
        Microsoft.DataFactory/factories/integrationRuntimes                            RESOURCE_GROUP  OPTIONAL  FILTER
        Microsoft.DataFactory/factories/managedVirtualNetworks                         RESOURCE_GROUP  OPTIONAL  FILTER
        Microsoft.DBforMariaDB/servers                                                 RESOURCE_GROUP  REQUIRED  FILTER
        Microsoft.DBforMariaDB/servers/configurations                                  RESOURCE_GROUP  OPTIONAL  FILTER
        Microsoft.DBforMariaDB/servers/databases                                       RESOURCE_GROUP  OPTIONAL  FILTER
        Microsoft.DBforMariaDB/servers/firewallRules                                   RESOURCE_GROUP  OPTIONAL  FILTER
        Microsoft.DBforMySQL/flexibleServers                                           RESOURCE_GROUP  REQUIRED  FILTER
        Microsoft.DBforMySQL/flexibleServers/administrators                            RESOURCE_GROUP  OPTIONAL  FILTER
        Microsoft.DBforMySQL/flexibleServers/configurations                            RESOURCE_GROUP  OPTIONAL  FILTER
        Microsoft.DBforMySQL/flexibleServers/databases                                 RESOURCE_GROUP  OPTIONAL  FILTER
        Microsoft.DBforMySQL/flexibleServers/firewallRules                             RESOURCE_GROUP  OPTIONAL  FILTER
        Microsoft.DBforPostgreSQL/flexibleServers                                      RESOURCE_GROUP  REQUIRED  FILTER
        Microsoft.DBforPostgreSQL/flexibleServers/administrators                       RESOURCE_GROUP  OPTIONAL  FILTER
        Microsoft.DBforPostgreSQL/flexibleServers/configurations                       RESOURCE_GROUP  OPTIONAL  FILTER
        Microsoft.DBforPostgreSQL/flexibleServers/databases                            RESOURCE_GROUP  OPTIONAL  FILTER
        Microsoft.DBforPostgreSQL/flexibleServers/firewallRules                        RESOURCE_GROUP  OPTIONAL  FILTER
        Microsoft.Devices/IotHubs                                                      RESOURCE_GROUP  REQUIRED  FILTER
        Microsoft.Devices/IotHubs/eventHubEndpoints/ConsumerGroups                     RESOURCE_GROUP  OPTIONAL  FILTER
        Microsoft.DocumentDB/databaseAccounts                                          RESOURCE_GROUP  REQUIRED  FILTER
        Microsoft.DocumentDB/databaseAccounts/sqlDatabases                             RESOURCE_GROUP  OPTIONAL  FILTER
        Microsoft.DocumentDB/databaseAccounts/sqlDatabases/containers                  RESOURCE_GROUP  OPTIONAL  FILTER
        Microsoft.DocumentDB/databaseAccounts/sqlDatabases/containers/throughputSettings  RESOURCE_GROUP  OPTIONAL  FILTER
        Microsoft.DocumentDB/databaseAccounts/sqlDatabases/throughputSettings          RESOURCE_GROUP  OPTIONAL  FILTER
        Microsoft.EventGrid/eventSubscriptions                                         EXTENSION       OPTIONAL  PROVIDER_SERVICE
        Microsoft.EventGrid/systemTopics                                               RESOURCE_GROUP  REQUIRED  PROVIDER_SERVICE
        Microsoft.EventGrid/systemTopics/eventSubscriptions                            RESOURCE_GROUP  OPTIONAL  PROVIDER_SERVICE
        Microsoft.EventGrid/topics                                                     RESOURCE_GROUP  REQUIRED  PROVIDER_SERVICE
        Microsoft.EventHub/namespaces                                                  RESOURCE_GROUP  REQUIRED  FILTER
        Microsoft.EventHub/namespaces/authorizationRules                               RESOURCE_GROUP  OPTIONAL  FILTER
        Microsoft.EventHub/namespaces/eventhubs                                        RESOURCE_GROUP  OPTIONAL  FILTER
        Microsoft.EventHub/namespaces/eventhubs/authorizationRules                     RESOURCE_GROUP  OPTIONAL  FILTER
        Microsoft.EventHub/namespaces/eventhubs/consumergroups                         RESOURCE_GROUP  OPTIONAL  FILTER
        Microsoft.EventHub/namespaces/networkRuleSets                                  RESOURCE_GROUP  OPTIONAL  FILTER
        Microsoft.Insights/actionGroups                                                RESOURCE_GROUP  REQUIRED  PROVIDER_SERVICE
        Microsoft.Insights/components                                                  RESOURCE_GROUP  REQUIRED  PROVIDER_SERVICE
        Microsoft.Insights/dataCollectionEndpoints                                     RESOURCE_GROUP  REQUIRED  PROVIDER_SERVICE
        Microsoft.Insights/dataCollectionRules                                         RESOURCE_GROUP  REQUIRED  PROVIDER_SERVICE
        Microsoft.Insights/diagnosticSettings                                          EXTENSION       OPTIONAL  PROVIDER_SERVICE
        Microsoft.Insights/metricAlerts                                                RESOURCE_GROUP  GLOBAL    PROVIDER_SERVICE
        Microsoft.KeyVault/managedHSMs                                                 RESOURCE_GROUP  REQUIRED  PROVIDER_SERVICE
        Microsoft.KeyVault/vaults                                                      RESOURCE_GROUP  REQUIRED  PROVIDER_SERVICE
        Microsoft.KeyVault/vaults/secrets                                              RESOURCE_GROUP  OPTIONAL  PROVIDER_SERVICE
        Microsoft.ManagedIdentity/identities                                           EXTENSION       OPTIONAL  FILTER
        Microsoft.ManagedIdentity/userAssignedIdentities                               RESOURCE_GROUP  REQUIRED  FILTER
        Microsoft.ManagedIdentity/userAssignedIdentities/federatedIdentityCredentials  RESOURCE_GROUP  OPTIONAL  FILTER
        Microsoft.Management/managementGroups                                          TENANT          NONE      FILTER
        Microsoft.Management/managementGroups/settings                                 TENANT          NONE      FILTER
        Microsoft.Management/managementGroups/subscriptions                            TENANT          NONE      FILTER
        Microsoft.Network/applicationGateways                                          RESOURCE_GROUP  REQUIRED  ARM_HANDLER
        Microsoft.Network/dnsZones                                                     RESOURCE_GROUP  GLOBAL    ARM_HANDLER
        Microsoft.Network/dnsZones/A                                                   RESOURCE_GROUP  OPTIONAL  ARM_HANDLER
        Microsoft.Network/dnsZones/AAAA                                                RESOURCE_GROUP  OPTIONAL  ARM_HANDLER
        Microsoft.Network/dnsZones/CAA                                                 RESOURCE_GROUP  OPTIONAL  ARM_HANDLER
        Microsoft.Network/dnsZones/CNAME                                               RESOURCE_GROUP  OPTIONAL  ARM_HANDLER
        Microsoft.Network/dnsZones/MX                                                  RESOURCE_GROUP  OPTIONAL  ARM_HANDLER
        Microsoft.Network/dnsZones/NS                                                  RESOURCE_GROUP  OPTIONAL  ARM_HANDLER
        Microsoft.Network/dnsZones/SOA                                                 RESOURCE_GROUP  OPTIONAL  ARM_HANDLER
        Microsoft.Network/dnsZones/SRV                                                 RESOURCE_GROUP  OPTIONAL  ARM_HANDLER
        Microsoft.Network/dnsZones/TXT                                                 RESOURCE_GROUP  OPTIONAL  ARM_HANDLER
        Microsoft.Network/loadBalancers                                                RESOURCE_GROUP  REQUIRED  ARM_HANDLER
        Microsoft.Network/loadBalancers/backendAddressPools                            RESOURCE_GROUP  OPTIONAL  ARM_HANDLER
        Microsoft.Network/natGateways                                                  RESOURCE_GROUP  REQUIRED  ARM_HANDLER
        Microsoft.Network/networkInterfaces                                            RESOURCE_GROUP  REQUIRED  ARM_HANDLER
        Microsoft.Network/networkSecurityGroups                                        RESOURCE_GROUP  REQUIRED  ARM_HANDLER
        Microsoft.Network/networkSecurityGroups/defaultSecurityRules                   RESOURCE_GROUP  OPTIONAL  ARM_HANDLER
        Microsoft.Network/networkSecurityGroups/securityRules                          RESOURCE_GROUP  OPTIONAL  ARM_HANDLER
        Microsoft.Network/privateDnsZones                                              RESOURCE_GROUP  GLOBAL    ARM_HANDLER
        Microsoft.Network/privateDnsZones/A                                            RESOURCE_GROUP  OPTIONAL  ARM_HANDLER
        Microsoft.Network/privateDnsZones/AAAA                                         RESOURCE_GROUP  OPTIONAL  ARM_HANDLER
        Microsoft.Network/privateDnsZones/CNAME                                        RESOURCE_GROUP  OPTIONAL  ARM_HANDLER
        Microsoft.Network/privateDnsZones/MX                                           RESOURCE_GROUP  OPTIONAL  ARM_HANDLER
        Microsoft.Network/privateDnsZones/PTR                                          RESOURCE_GROUP  OPTIONAL  ARM_HANDLER
        Microsoft.Network/privateDnsZones/SOA                                          RESOURCE_GROUP  OPTIONAL  ARM_HANDLER
        Microsoft.Network/privateDnsZones/SRV                                          RESOURCE_GROUP  OPTIONAL  ARM_HANDLER
        Microsoft.Network/privateDnsZones/TXT                                          RESOURCE_GROUP  OPTIONAL  ARM_HANDLER
        Microsoft.Network/privateDnsZones/virtualNetworkLinks                          RESOURCE_GROUP  GLOBAL    ARM_HANDLER
        Microsoft.Network/privateEndpoints                                             RESOURCE_GROUP  REQUIRED  ARM_HANDLER
        Microsoft.Network/privateEndpoints/privateDnsZoneGroups                        RESOURCE_GROUP  OPTIONAL  ARM_HANDLER
        Microsoft.Network/privateLinkServices                                          RESOURCE_GROUP  REQUIRED  ARM_HANDLER
        Microsoft.Network/publicIPAddresses                                            RESOURCE_GROUP  REQUIRED  ARM_HANDLER
        Microsoft.Network/publicIPPrefixes                                             RESOURCE_GROUP  REQUIRED  ARM_HANDLER
        Microsoft.Network/virtualNetworks                                              RESOURCE_GROUP  REQUIRED  ARM_HANDLER
        Microsoft.Network/virtualNetworks/subnets                                      RESOURCE_GROUP  OPTIONAL  ARM_HANDLER
        Microsoft.OperationalInsights/workspaces                                       RESOURCE_GROUP  REQUIRED  PROVIDER_SERVICE
        Microsoft.OperationsManagement/solutions                                       RESOURCE_GROUP  REQUIRED  PROVIDER_SERVICE
        Microsoft.PolicyInsights/policyMetadata                                        TENANT          NONE      FILTER
        Microsoft.RecoveryServices/vaults                                              RESOURCE_GROUP  REQUIRED  FILTER
        Microsoft.RecoveryServices/vaults/backupconfig                                 RESOURCE_GROUP  OPTIONAL  FILTER
        Microsoft.RecoveryServices/vaults/backupFabrics/protectionContainers           RESOURCE_GROUP  OPTIONAL  FILTER
        Microsoft.RecoveryServices/vaults/backupFabrics/protectionContainers/protectedItems  RESOURCE_GROUP  OPTIONAL  FILTER
        Microsoft.RecoveryServices/vaults/backupJobs                                   RESOURCE_GROUP  OPTIONAL  FILTER
        Microsoft.RecoveryServices/vaults/backupPolicies                               RESOURCE_GROUP  OPTIONAL  FILTER
        Microsoft.RecoveryServices/vaults/backupstorageconfig                          RESOURCE_GROUP  OPTIONAL  FILTER
        Microsoft.RecoveryServices/vaults/replicationVaultSettings                     RESOURCE_GROUP  OPTIONAL  FILTER
        Microsoft.ResourceGraph/queries                                                RESOURCE_GROUP  GLOBAL    FILTER
        Microsoft.Resources/deployments                                                RESOURCE_GROUP  OPTIONAL  ARM_HANDLER
        Microsoft.Resources/resourceGroups                                             SUBSCRIPTION    REQUIRED  ARM_HANDLER
        Microsoft.Resources/tags                                                       EXTENSION       NONE      ARM_HANDLER
        Microsoft.Search/searchServices                                                RESOURCE_GROUP  REQUIRED  FILTER
        Microsoft.ServiceBus/namespaces                                                RESOURCE_GROUP  REQUIRED  FILTER
        Microsoft.ServiceBus/namespaces/AuthorizationRules                             RESOURCE_GROUP  OPTIONAL  FILTER
        Microsoft.ServiceBus/namespaces/disasterRecoveryConfigs                        RESOURCE_GROUP  OPTIONAL  FILTER
        Microsoft.ServiceBus/namespaces/networkRuleSets                                RESOURCE_GROUP  OPTIONAL  FILTER
        Microsoft.ServiceBus/namespaces/queues                                         RESOURCE_GROUP  OPTIONAL  FILTER
        Microsoft.ServiceBus/namespaces/queues/authorizationRules                      RESOURCE_GROUP  OPTIONAL  FILTER
        Microsoft.ServiceBus/namespaces/topics                                         RESOURCE_GROUP  OPTIONAL  FILTER
        Microsoft.ServiceBus/namespaces/topics/authorizationRules                      RESOURCE_GROUP  OPTIONAL  FILTER
        Microsoft.ServiceBus/namespaces/topics/subscriptions                           RESOURCE_GROUP  OPTIONAL  FILTER
        Microsoft.ServiceBus/namespaces/topics/subscriptions/rules                     RESOURCE_GROUP  OPTIONAL  FILTER
        Microsoft.Sql/servers                                                          RESOURCE_GROUP  REQUIRED  FILTER
        Microsoft.Sql/servers/administrators                                           RESOURCE_GROUP  OPTIONAL  FILTER
        Microsoft.Sql/servers/azureADOnlyAuthentications                               RESOURCE_GROUP  OPTIONAL  FILTER
        Microsoft.Sql/servers/connectionPolicies                                       RESOURCE_GROUP  OPTIONAL  FILTER
        Microsoft.Sql/servers/databases                                                RESOURCE_GROUP  OPTIONAL  FILTER
        Microsoft.Sql/servers/databases/backupLongTermRetentionPolicies                RESOURCE_GROUP  OPTIONAL  FILTER
        Microsoft.Sql/servers/databases/backupShortTermRetentionPolicies               RESOURCE_GROUP  OPTIONAL  FILTER
        Microsoft.Sql/servers/databases/geoBackupPolicies                              RESOURCE_GROUP  OPTIONAL  FILTER
        Microsoft.Sql/servers/databases/securityAlertPolicies                          RESOURCE_GROUP  OPTIONAL  FILTER
        Microsoft.Sql/servers/databases/transparentDataEncryption                      RESOURCE_GROUP  OPTIONAL  FILTER
        Microsoft.Sql/servers/firewallRules                                            RESOURCE_GROUP  OPTIONAL  FILTER
        Microsoft.Sql/servers/restorableDroppedDatabases                               RESOURCE_GROUP  OPTIONAL  FILTER
        Microsoft.Sql/servers/sqlVulnerabilityAssessments                              RESOURCE_GROUP  OPTIONAL  FILTER
        Microsoft.SqlVirtualMachine/sqlVirtualMachines                                 RESOURCE_GROUP  REQUIRED  FILTER
        Microsoft.Storage/storageAccounts                                              RESOURCE_GROUP  REQUIRED  PROVIDER_SERVICE
        Microsoft.Storage/storageAccounts/accountMigrations                            RESOURCE_GROUP  OPTIONAL  PROVIDER_SERVICE
        Microsoft.Storage/storageAccounts/blobServices                                 RESOURCE_GROUP  OPTIONAL  PROVIDER_SERVICE
        Microsoft.Storage/storageAccounts/blobServices/containers                      RESOURCE_GROUP  OPTIONAL  PROVIDER_SERVICE
        Microsoft.Storage/storageAccounts/managementPolicies                           RESOURCE_GROUP  OPTIONAL  PROVIDER_SERVICE
        Microsoft.Storage/storageAccounts/queueServices                                RESOURCE_GROUP  OPTIONAL  PROVIDER_SERVICE
        Microsoft.Storage/storageAccounts/queueServices/queues                         RESOURCE_GROUP  OPTIONAL  PROVIDER_SERVICE
        Microsoft.Web/serverFarms                                                      RESOURCE_GROUP  REQUIRED  PROVIDER_SERVICE
        Microsoft.Web/sites                                                            RESOURCE_GROUP  REQUIRED  PROVIDER_SERVICE
        Microsoft.Web/sites/basicPublishingCredentialsPolicies                         RESOURCE_GROUP  OPTIONAL  PROVIDER_SERVICE
        Microsoft.Web/sites/config                                                     RESOURCE_GROUP  OPTIONAL  PROVIDER_SERVICE
        Microsoft.Web/sites/slots                                                      RESOURCE_GROUP  OPTIONAL  PROVIDER_SERVICE
        Microsoft.Web/sites/slots/basicPublishingCredentialsPolicies                   RESOURCE_GROUP  OPTIONAL  PROVIDER_SERVICE
        Microsoft.Web/sites/slots/config                                               RESOURCE_GROUP  OPTIONAL  PROVIDER_SERVICE
        """;

    /** The types that declare a name rule or a global DNS name: their bounds, suffix and conflict answer. */
    private static final String NAMED = """
        Microsoft.ApiManagement/service    1-50    APIM    409    ServiceAlreadyExists
        Microsoft.App/containerApps    2-32    null    0    null
        Microsoft.Authorization/policyAssignments    1-64    null    0    null
        Microsoft.Authorization/policyDefinitions    1-64    null    0    null
        Microsoft.Authorization/policyExemptions    1-64    null    0    null
        Microsoft.Authorization/policySetDefinitions    1-64    null    0    null
        Microsoft.Authorization/roleAssignments    36-36    null    0    null
        Microsoft.Cache/redis    1-63    REDIS    409    NameNotAvailable
        Microsoft.CognitiveServices/accounts    2-64    null    0    null
        Microsoft.Communication/communicationServices    1-63     COMMUNICATION    409    Conflict
        Microsoft.Communication/emailServices            1-63     null    0    null
        Microsoft.Communication/emailServices/domains    1-253    null    0    null
        Microsoft.Compute/virtualMachines    1-64    null    0    null
        Microsoft.ContainerInstance/containerGroups    1-63    null    0    null
        Microsoft.ContainerRegistry/registries    5-50    ACR    409    AlreadyInUse
        Microsoft.ContainerService/managedClusters               1-63    null    0    null
        Microsoft.ContainerService/managedClusters/agentPools    1-12    null    0    null
        Microsoft.DataFactory/factories    0-2147483647    DATAFACTORY    409    DataFactoryNameInUse
        Microsoft.DBforMariaDB/servers    3-63    MARIADB    409    ServerNameAlreadyExists
        Microsoft.DBforMySQL/flexibleServers    3-63    MYSQL    409    ServerNameAlreadyExists
        Microsoft.DBforPostgreSQL/flexibleServers    3-63    POSTGRES    409    ServerNameAlreadyExists
        Microsoft.Devices/IotHubs    3-50    IOTHUB    409    Conflict
        Microsoft.Devices/IotHubs/eventHubEndpoints/ConsumerGroups    1-50    null    0    null
        Microsoft.DocumentDB/databaseAccounts    3-50    COSMOS    409    Conflict
        Microsoft.EventGrid/eventSubscriptions    3-64    null    0    null
        Microsoft.EventGrid/systemTopics    3-128    null    0    null
        Microsoft.EventGrid/systemTopics/eventSubscriptions    3-64    null    0    null
        Microsoft.EventGrid/topics    3-50    null    0    null
        Microsoft.EventHub/namespaces    6-50    SERVICEBUS    409    Conflict
        Microsoft.EventHub/namespaces/eventhubs    1-256    null    0    null
        Microsoft.EventHub/namespaces/eventhubs/consumergroups    1-50    null    0    null
        Microsoft.Insights/actionGroups    1-260    null    0    null
        Microsoft.Insights/metricAlerts    1-260    null    0    null
        Microsoft.KeyVault/managedHSMs    3-24    MHSM    409    Conflict
        Microsoft.KeyVault/vaults    3-24    KEYVAULT    409    VaultAlreadyExists
        Microsoft.KeyVault/vaults/secrets    1-127    null    0    null
        Microsoft.ManagedIdentity/userAssignedIdentities    3-128    null    0    null
        Microsoft.ManagedIdentity/userAssignedIdentities/federatedIdentityCredentials    3-120    null    0    null
        Microsoft.Network/networkInterfaces        1-80    null    0    null
        Microsoft.Network/networkSecurityGroups    1-80    null    0    null
        Microsoft.Network/publicIPAddresses        1-80    null    0    null
        Microsoft.Network/publicIPPrefixes         1-80    null    0    null
        Microsoft.Network/virtualNetworks          2-64    null    0    null
        Microsoft.Network/virtualNetworks/subnets  1-80    null    0    null
        Microsoft.OperationalInsights/workspaces    4-63    null    0    null
        Microsoft.Search/searchServices    2-60    SEARCH    409    Conflict
        Microsoft.ServiceBus/namespaces    6-50    SERVICEBUS    409    Conflict
        Microsoft.Sql/servers                  1-63     SQL     400    NameAlreadyExists
        Microsoft.Sql/servers/databases        1-128    null    0      null
        Microsoft.Sql/servers/firewallRules    1-128    null    0      null
        Microsoft.Storage/storageAccounts    3-24    BLOB    409    StorageAccountAlreadyTaken
        Microsoft.Web/sites    2-60    WEB    409    Conflict
        Microsoft.Web/sites/slots    2-59    null    0    null
        """;

    @Inject
    ArmTypeRegistry registry;

    @Test
    void theDeclaredTypesMatchTheGoldenTable() {
        List<String> golden = GOLDEN.lines().map(String::strip).filter(line -> !line.isEmpty())
            .map(line -> line.replaceAll("\\s+", " ")).toList();
        List<String> actual = registry.surfaces().stream()
            .flatMap(surface -> surface.types().stream()
                .map(type -> type.type() + " " + type.scope() + " " + type.location() + " " + surface.lane()))
            .sorted(Comparator.comparing(String::toLowerCase))
            .collect(Collectors.toList());
        assertEquals(String.join("\n", golden), String.join("\n", actual));
    }

    @Test
    void theNamedTypesMatchTheGoldenTable() {
        List<String> golden = NAMED.lines().map(String::strip).filter(line -> !line.isEmpty())
            .map(line -> line.replaceAll("\\s+", " ")).toList();
        List<String> actual = registry.surfaces().stream()
            .flatMap(surface -> surface.types().stream())
            .filter(type -> type.name() != NameRule.NONE || type.globalName().declared())
            .map(type -> type.type() + " " + type.name().minLength() + "-" + type.name().maxLength() + " "
                + type.globalName().suffix() + " " + type.globalName().conflictStatus() + " "
                + type.globalName().conflictCode())
            .sorted(Comparator.comparing(String::toLowerCase))
            .collect(Collectors.toList());
        assertEquals(String.join("\n", golden), String.join("\n", actual));
    }
}
