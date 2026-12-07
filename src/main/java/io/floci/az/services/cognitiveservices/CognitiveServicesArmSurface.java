package io.floci.az.services.cognitiveservices;

import io.floci.az.core.arm.ArmLane;
import io.floci.az.core.arm.ArmResourceType;
import io.floci.az.core.arm.ArmSurface;
import io.floci.az.core.arm.ArmSurfaceProvider;
import io.floci.az.core.arm.LocationPolicy;
import io.floci.az.core.arm.NameRule;
import jakarta.enterprise.context.ApplicationScoped;

import java.util.List;
import java.util.regex.Pattern;

/** The ARM resource types {@link CognitiveServicesArmService} serves. */
@ApplicationScoped
public class CognitiveServicesArmSurface implements ArmSurfaceProvider {

    static final String NAMESPACE = "Microsoft.CognitiveServices";

    static final String ACCOUNTS = "accounts";
    static final String DEPLOYMENTS = "accounts/deployments";

    /**
     * 2 to 64 letters, digits, underscores, dots and hyphens, starting with a letter or digit: the {@code accountName}
     * path parameter (2026-03-01), {@code ^[a-zA-Z0-9][a-zA-Z0-9_.-]*$}.
     */
    static final NameRule ACCOUNT_NAME = new NameRule(2, 64, Pattern.compile("[a-zA-Z0-9][a-zA-Z0-9_.-]*"),
        "InvalidResourceName",
        "The resource name '%s' is invalid: an account name is 2 to 64 letters, digits, underscores, dots and "
            + "hyphens, and starts with a letter or digit.");

    /**
     * An account's global DNS label is its {@code customSubDomainName}, not its resource name, so the type declares no
     * global name: two accounts in different resource groups may share a name.
     */
    private static final List<ArmSurface> SURFACES = List.of(
        new ArmSurface(NAMESPACE, ArmLane.PROVIDER_SERVICE, List.of(
            ArmResourceType.resourceGroup(NAMESPACE, ACCOUNTS, LocationPolicy.REQUIRED)
                .withName(ACCOUNT_NAME),
            ArmResourceType.child(NAMESPACE, DEPLOYMENTS))));

    @Override
    public List<ArmSurface> armSurfaces() {
        return SURFACES;
    }
}
