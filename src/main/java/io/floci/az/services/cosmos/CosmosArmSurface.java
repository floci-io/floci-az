package io.floci.az.services.cosmos;

import io.floci.az.core.arm.ArmLane;
import io.floci.az.core.arm.ArmResourceType;
import io.floci.az.core.arm.ArmSurface;
import io.floci.az.core.arm.ArmSurfaceProvider;
import io.floci.az.core.arm.GlobalName;
import io.floci.az.core.arm.LocationPolicy;
import io.floci.az.core.arm.NameRule;
import io.floci.az.core.cloud.CloudSuffix;
import jakarta.enterprise.context.ApplicationScoped;

import java.util.List;
import java.util.regex.Pattern;

/** The ARM resource types {@link CosmosHandler} serves through {@link CosmosArmService}. */
@ApplicationScoped
public class CosmosArmSurface implements ArmSurfaceProvider {

    public static final String NAMESPACE = "Microsoft.DocumentDB";

    static final String ACCOUNTS = "databaseAccounts";
    static final String SQL_DATABASES = "databaseAccounts/sqlDatabases";
    static final String SQL_CONTAINERS = "databaseAccounts/sqlDatabases/containers";
    static final String SQL_DATABASE_THROUGHPUT = "databaseAccounts/sqlDatabases/throughputSettings";
    static final String SQL_CONTAINER_THROUGHPUT = "databaseAccounts/sqlDatabases/containers/throughputSettings";

    /**
     * 3 to 50 lowercase letters, digits and hyphens: the rule azurerm validates {@code azurerm_cosmosdb_account.name}
     * with ({@code cosmosdb_account_resource.go}).
     */
    static final NameRule ACCOUNT_NAME = new NameRule(3, 50,
        Pattern.compile("[-a-z0-9]{3,50}"),
        "InvalidResourceName",
        "The resource name '%s' is invalid: a Cosmos DB account name is 3 to 50 lowercase letters, digits and "
            + "hyphens.");

    /**
     * An account name is a global DNS label under {@code documents.azure.com}. No public source gives Azure's
     * create-conflict answer, so ARM's generic {@code Conflict} stands in.
     */
    static final GlobalName ACCOUNT_DNS_NAME = new GlobalName(CloudSuffix.COSMOS, 409, "Conflict",
        "The database account name '%s' is already in use.");

    private static final List<ArmSurface> SURFACES = List.of(
        new ArmSurface(NAMESPACE, ArmLane.FILTER, List.of(
            ArmResourceType.resourceGroup(NAMESPACE, ACCOUNTS, LocationPolicy.REQUIRED)
                .withName(ACCOUNT_NAME)
                .withGlobalName(ACCOUNT_DNS_NAME),
            ArmResourceType.child(NAMESPACE, SQL_DATABASES),
            ArmResourceType.child(NAMESPACE, SQL_CONTAINERS),
            ArmResourceType.child(NAMESPACE, SQL_DATABASE_THROUGHPUT),
            ArmResourceType.child(NAMESPACE, SQL_CONTAINER_THROUGHPUT))));

    @Override
    public List<ArmSurface> armSurfaces() {
        return SURFACES;
    }
}
