package io.floci.az.services.recoveryservices;

import io.floci.az.core.arm.ArmLane;
import io.floci.az.core.arm.ArmResourceType;
import io.floci.az.core.arm.ArmSurface;
import io.floci.az.core.arm.ArmSurfaceProvider;
import io.floci.az.core.arm.LocationPolicy;
import jakarta.enterprise.context.ApplicationScoped;

import java.util.List;

/**
 * The ARM resource types {@link RecoveryServicesHandler} serves. No {@code NameRule} is declared: the service refuses
 * a bad name itself, in every mode, so {@link RecoveryServicesArmService} does it.
 */
@ApplicationScoped
public class RecoveryServicesArmSurface implements ArmSurfaceProvider {

    static final String NAMESPACE = "Microsoft.RecoveryServices";

    private static final List<ArmSurface> SURFACES = List.of(
        new ArmSurface(NAMESPACE, ArmLane.FILTER, List.of(
            ArmResourceType.resourceGroup(NAMESPACE, "vaults", LocationPolicy.REQUIRED),
            ArmResourceType.child(NAMESPACE, "vaults/backupPolicies"),
            ArmResourceType.child(NAMESPACE, "vaults/backupFabrics/protectionContainers"),
            ArmResourceType.child(NAMESPACE, "vaults/backupFabrics/protectionContainers/protectedItems"),
            ArmResourceType.child(NAMESPACE, "vaults/backupJobs"),
            ArmResourceType.child(NAMESPACE, "vaults/backupconfig"),
            ArmResourceType.child(NAMESPACE, "vaults/backupstorageconfig"),
            ArmResourceType.child(NAMESPACE, "vaults/replicationVaultSettings"))));

    @Override
    public List<ArmSurface> armSurfaces() {
        return SURFACES;
    }
}
