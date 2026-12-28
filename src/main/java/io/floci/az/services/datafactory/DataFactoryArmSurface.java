package io.floci.az.services.datafactory;

import io.floci.az.core.arm.ArmLane;
import io.floci.az.core.arm.ArmResourceType;
import io.floci.az.core.arm.ArmSurface;
import io.floci.az.core.arm.ArmSurfaceProvider;
import io.floci.az.core.arm.GlobalName;
import io.floci.az.core.arm.LocationPolicy;
import io.floci.az.core.cloud.CloudSuffix;
import jakarta.enterprise.context.ApplicationScoped;

import java.util.List;

/**
 * The ARM resource types {@link DataFactoryHandler} serves. No {@code NameRule} is declared: Data Factory refuses a
 * bad name itself, after ARM has checked the body and the location, and in every mode, so {@link DataFactoryArmService}
 * does it.
 */
@ApplicationScoped
public class DataFactoryArmSurface implements ArmSurfaceProvider {

    static final String NAMESPACE = "Microsoft.DataFactory";

    /** A factory name is unique across Azure: it is a DNS label under {@code {location}.datafactory.azure.net}. */
    static final GlobalName FACTORY_NAME = new GlobalName(CloudSuffix.DATAFACTORY, 409, "DataFactoryNameInUse",
        "The specified resource name '%s' is already in use. Resource names must be globally unique.")
        .answeredBy(name -> DataFactoryErrors.error(409, "DataFactoryNameInUse", "The specified resource name '" + name
            + "' is already in use. Resource names must be globally unique."));

    private static final List<ArmSurface> SURFACES = List.of(
        new ArmSurface(NAMESPACE, ArmLane.FILTER, List.of(
            ArmResourceType.resourceGroup(NAMESPACE, "factories", LocationPolicy.REQUIRED)
                .withGlobalName(FACTORY_NAME),
            ArmResourceType.child(NAMESPACE, "factories/integrationRuntimes"),
            ArmResourceType.child(NAMESPACE, "factories/managedVirtualNetworks"))));

    @Override
    public List<ArmSurface> armSurfaces() {
        return SURFACES;
    }
}
