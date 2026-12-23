package io.floci.az.services.aks;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

public class AksModels {

    @RegisterForReflection
    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public static class ManagedCluster {
        /** Azure's {@code sku.name} and {@code sku.tier} for a cluster created without them. */
        public static final String DEFAULT_SKU_NAME = "Base";
        public static final String DEFAULT_SKU_TIER = "Free";
        /** Azure's {@code properties.supportPlan} for a cluster created without one. */
        public static final String DEFAULT_SUPPORT_PLAN = "KubernetesOfficial";
        /** Azure's {@code properties.autoUpgradeProfile.nodeOSUpgradeChannel} for a cluster created without one. */
        public static final String DEFAULT_NODE_OS_UPGRADE_CHANNEL = "NodeImage";
        /** Azure's {@code properties.nodeProvisioningProfile} members for a cluster created without them. */
        public static final String DEFAULT_NODE_PROVISIONING_MODE = "Manual";
        public static final String DEFAULT_NODE_PROVISIONING_NODE_POOLS = "Auto";

        /** Short unique ID used for Docker container naming: floci-az-aks-{instanceId}. */
        private String instanceId;
        private String subscriptionId;
        private String resourceGroup;
        private String name;
        private String location;
        private String kubernetesVersion;
        private String provisioningState;
        private String dnsPrefix;
        private String fqdn;
        /** Public API server endpoint (container-DNS resolvable inside Docker, or localhost outside). */
        private String endpoint;
        /** Internal endpoint used for readiness polling (IP-based, works on default bridge). */
        private String internalEndpoint;
        private String containerId;
        /** Base64-encoded kubeconfig extracted from k3s (or a mock kubeconfig). */
        private String kubeconfig;
        /** Base64-encoded certificate authority data from the cluster. */
        private String caData;
        private Instant createdAt;
        private Map<String, String> tags;
        private List<AgentPoolProfile> agentPoolProfiles;
        /** {@code properties.networkProfile} as the cluster was created with it, Azure's defaults filled in. */
        private Map<String, Object> networkProfile;
        /** {@code sku.name} and {@code sku.tier}; {@code null} on a cluster stored before they were kept. */
        private String skuName;
        private String skuTier;
        /** The cluster's {@code identity}, as {@code ArmIdentities.resolve} returned it; {@code null} for none. */
        private Map<String, Object> identity;
        /** {@code properties.supportPlan}; {@code null} on a cluster stored before it was kept. */
        private String supportPlan;
        /**
         * {@code properties.autoUpgradeProfile} as sent, Azure's {@code nodeOSUpgradeChannel} default filled in;
         * {@code null} on a cluster stored before it was kept.
         */
        private Map<String, Object> autoUpgradeProfile;
        /** {@code properties.disableLocalAccounts}; {@code null} when no PUT sent it. */
        private Boolean disableLocalAccounts;
        /** {@code properties.aadProfile} as sent, the request's tenant filled in; {@code null} when no PUT sent it. */
        private Map<String, Object> aadProfile;
        private Map<String, Object> oidcIssuerProfile;
        /**
         * Issuer id assigned the first time OIDC is enabled. Kept for the life of this cluster so later
         * updates rebuild the same URL. Absent from the ARM document. A new cluster gets a new id.
         */
        private String oidcIssuerId;
        private Map<String, Object> securityProfile;
        /**
         * {@code properties.nodeProvisioningProfile} as sent, Azure's {@code mode} and {@code defaultNodePools}
         * defaults filled in; {@code null} on a cluster stored before it was kept.
         */
        private Map<String, Object> nodeProvisioningProfile;

        public String getInstanceId() { return instanceId; }
        public void setInstanceId(String instanceId) { this.instanceId = instanceId; }

        public String getSubscriptionId() { return subscriptionId; }
        public void setSubscriptionId(String subscriptionId) { this.subscriptionId = subscriptionId; }

        public String getResourceGroup() { return resourceGroup; }
        public void setResourceGroup(String resourceGroup) { this.resourceGroup = resourceGroup; }

        public String getName() { return name; }
        public void setName(String name) { this.name = name; }

        public String getLocation() { return location; }
        public void setLocation(String location) { this.location = location; }

        public String getKubernetesVersion() { return kubernetesVersion; }
        public void setKubernetesVersion(String kubernetesVersion) { this.kubernetesVersion = kubernetesVersion; }

        public String getProvisioningState() { return provisioningState; }
        public void setProvisioningState(String provisioningState) { this.provisioningState = provisioningState; }

        public String getDnsPrefix() { return dnsPrefix; }
        public void setDnsPrefix(String dnsPrefix) { this.dnsPrefix = dnsPrefix; }

        public String getFqdn() { return fqdn; }
        public void setFqdn(String fqdn) { this.fqdn = fqdn; }

        public String getEndpoint() { return endpoint; }
        public void setEndpoint(String endpoint) { this.endpoint = endpoint; }

        public String getInternalEndpoint() { return internalEndpoint; }
        public void setInternalEndpoint(String internalEndpoint) { this.internalEndpoint = internalEndpoint; }

        public String getContainerId() { return containerId; }
        public void setContainerId(String containerId) { this.containerId = containerId; }

        public String getKubeconfig() { return kubeconfig; }
        public void setKubeconfig(String kubeconfig) { this.kubeconfig = kubeconfig; }

        public String getCaData() { return caData; }
        public void setCaData(String caData) { this.caData = caData; }

        public Instant getCreatedAt() { return createdAt; }
        public void setCreatedAt(Instant createdAt) { this.createdAt = createdAt; }

        public Map<String, String> getTags() { return tags; }
        public void setTags(Map<String, String> tags) { this.tags = tags; }

        public List<AgentPoolProfile> getAgentPoolProfiles() { return agentPoolProfiles; }
        public void setAgentPoolProfiles(List<AgentPoolProfile> agentPoolProfiles) {
            this.agentPoolProfiles = agentPoolProfiles;
        }

        public Map<String, Object> getNetworkProfile() { return networkProfile; }
        public void setNetworkProfile(Map<String, Object> networkProfile) { this.networkProfile = networkProfile; }

        public String getSkuName() { return skuName; }
        public void setSkuName(String skuName) { this.skuName = skuName; }

        public String getSkuTier() { return skuTier; }
        public void setSkuTier(String skuTier) { this.skuTier = skuTier; }

        public Map<String, Object> getIdentity() { return identity; }
        public void setIdentity(Map<String, Object> identity) { this.identity = identity; }

        public String getSupportPlan() { return supportPlan; }
        public void setSupportPlan(String supportPlan) { this.supportPlan = supportPlan; }

        public Map<String, Object> getAutoUpgradeProfile() { return autoUpgradeProfile; }
        public void setAutoUpgradeProfile(Map<String, Object> autoUpgradeProfile) {
            this.autoUpgradeProfile = autoUpgradeProfile;
        }

        public Boolean getDisableLocalAccounts() { return disableLocalAccounts; }
        public void setDisableLocalAccounts(Boolean disableLocalAccounts) {
            this.disableLocalAccounts = disableLocalAccounts;
        }

        public Map<String, Object> getOidcIssuerProfile() { return oidcIssuerProfile; }
        public void setOidcIssuerProfile(Map<String, Object> profile) { oidcIssuerProfile = profile; }
        public String getOidcIssuerId() { return oidcIssuerId; }
        public void setOidcIssuerId(String oidcIssuerId) { this.oidcIssuerId = oidcIssuerId; }
        public Map<String, Object> getSecurityProfile() { return securityProfile; }
        public void setSecurityProfile(Map<String, Object> profile) { securityProfile = profile; }
        public String issuerUrl() {
            return oidcIssuerProfile != null && Boolean.TRUE.equals(oidcIssuerProfile.get("enabled"))
                    ? (String) oidcIssuerProfile.get("issuerURL") : null;
        }
        public Map<String, Object> getAadProfile() { return aadProfile; }
        public void setAadProfile(Map<String, Object> aadProfile) { this.aadProfile = aadProfile; }

        public Map<String, Object> getNodeProvisioningProfile() { return nodeProvisioningProfile; }
        public void setNodeProvisioningProfile(Map<String, Object> nodeProvisioningProfile) {
            this.nodeProvisioningProfile = nodeProvisioningProfile;
        }

        /** ARM resource ID for this cluster. */
        public String armId() {
            return String.format(
                "/subscriptions/%s/resourceGroups/%s/providers/Microsoft.ContainerService/managedClusters/%s",
                subscriptionId, resourceGroup, name);
        }
    }

    @RegisterForReflection
    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public static class AgentPoolProfile {
        private String name;
        private int count;
        private String vmSize;
        private String osType;
        private String mode;
        /** {@code VirtualMachineScaleSets}, {@code AvailabilitySet} or {@code VirtualMachines}. */
        private String type;
        private String provisioningState;
        /** Null when the request did not set it; Azure omits the field for an unset disk size. */
        private Integer osDiskSizeGB;
        /** The pool's rolling-upgrade settings as Azure echoes them, or null when unset. */
        private Map<String, Object> upgradeSettings;
        /** The tags of the pool's scale set, separate from the cluster's, or null when never set. */
        private Map<String, String> tags;

        public String getName() { return name; }
        public void setName(String name) { this.name = name; }

        public int getCount() { return count; }
        public void setCount(int count) { this.count = count; }

        public String getVmSize() { return vmSize; }
        public void setVmSize(String vmSize) { this.vmSize = vmSize; }

        public String getOsType() { return osType; }
        public void setOsType(String osType) { this.osType = osType; }

        public String getMode() { return mode; }
        public void setMode(String mode) { this.mode = mode; }

        /** The pool's type; a pool stored before the field existed reads as Azure's default. */
        public String getType() { return type != null ? type : DEFAULT_TYPE; }
        public void setType(String type) { this.type = type; }

        public String getProvisioningState() { return provisioningState; }
        public void setProvisioningState(String provisioningState) { this.provisioningState = provisioningState; }

        public Integer getOsDiskSizeGB() { return osDiskSizeGB; }
        public void setOsDiskSizeGB(Integer osDiskSizeGB) { this.osDiskSizeGB = osDiskSizeGB; }

        public Map<String, Object> getUpgradeSettings() { return upgradeSettings; }
        public void setUpgradeSettings(Map<String, Object> upgradeSettings) { this.upgradeSettings = upgradeSettings; }

        public Map<String, String> getTags() { return tags; }
        public void setTags(Map<String, String> tags) { this.tags = tags; }

        /** The type Azure gives a pool whose request names none. */
        public static final String DEFAULT_TYPE = "VirtualMachineScaleSets";

        public static AgentPoolProfile defaultPool() {
            AgentPoolProfile p = new AgentPoolProfile();
            p.name = "nodepool1";
            p.count = 1;
            p.vmSize = "Standard_DS2_v2";
            p.osType = "Linux";
            p.mode = "System";
            p.type = DEFAULT_TYPE;
            p.provisioningState = "Succeeded";
            return p;
        }
    }
}
