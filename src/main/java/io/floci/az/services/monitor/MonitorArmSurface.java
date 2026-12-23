package io.floci.az.services.monitor;

import io.floci.az.core.arm.ArmLane;
import io.floci.az.core.arm.ArmResourceType;
import io.floci.az.core.arm.ArmScopeKind;
import io.floci.az.core.arm.ArmSurface;
import io.floci.az.core.arm.ArmSurfaceProvider;
import io.floci.az.core.arm.LocationPolicy;
import io.floci.az.core.arm.NameRule;
import jakarta.enterprise.context.ApplicationScoped;

import java.util.List;
import java.util.regex.Pattern;

/** The ARM resource types {@link MonitorHandler} serves. */
@ApplicationScoped
public class MonitorArmSurface implements ArmSurfaceProvider {

    private static final String INSIGHTS = "Microsoft.Insights";
    private static final String OPERATIONAL_INSIGHTS = "Microsoft.OperationalInsights";
    private static final String OPERATIONS_MANAGEMENT = MonitorSolutions.NAMESPACE;

    /**
     * The {@code workspaceName} parameter of {@code Workspaces_CreateOrUpdate} (the same at 2022-10-01, 2023-09-01
     * and 2025-07-01): 4 to 63 letters, digits and hyphens, starting and ending with a letter or digit, as
     * {@code resource-name-rules.md} says too. Neither source gives a rule for data collection endpoints, rules or
     * diagnostic settings, so they declare none. {@code resource-name-rules.md} has a rule for Application Insights
     * components that is not declared here.
     */
    static final NameRule WORKSPACE_NAME = new NameRule(4, 63, Pattern.compile("[A-Za-z0-9][A-Za-z0-9-]+[A-Za-z0-9]"),
        "InvalidResourceName",
        "The resource name '%s' is invalid: a workspace name is 4 to 63 letters, digits and hyphens, starting and "
            + "ending with a letter or digit.");

    /**
     * {@code resource-name-rules.md}: 1 to 260 characters without {@code *#&+:<>?@%{}\/|} or control characters, not
     * ending with a space or a period.
     */
    static final NameRule METRIC_ALERT_NAME = new NameRule(1, 260,
        Pattern.compile("[^*#&+:<>?@%{}\\\\/|\\p{Cntrl}]*[^*#&+:<>?@%{}\\\\/|\\p{Cntrl}. ]"), "InvalidResourceName",
        "The resource name '%s' is invalid: a metric alert name is 1 to 260 characters without *#&+:<>?@%%{}\\/| or "
            + "control characters, and does not end with a space or a period.");

    /**
     * {@code resource-name-rules.md}: 1 to 260 characters without {@code :<>+/&%\?|} or control characters, not ending
     * with a space or a period.
     */
    static final NameRule ACTION_GROUP_NAME = new NameRule(1, 260,
        Pattern.compile("[^:<>+/&%\\\\?|\\p{Cntrl}]*[^:<>+/&%\\\\?|\\p{Cntrl}. ]"), "InvalidResourceName",
        "The resource name '%s' is invalid: an action group name is 1 to 260 characters without :<>+/&%%\\?| or "
            + "control characters, and does not end with a space or a period.");

    private static final List<ArmSurface> SURFACES = List.of(
        new ArmSurface(INSIGHTS, ArmLane.PROVIDER_SERVICE, List.of(
            ArmResourceType.resourceGroup(INSIGHTS, "dataCollectionEndpoints", LocationPolicy.REQUIRED),
            ArmResourceType.resourceGroup(INSIGHTS, "dataCollectionRules", LocationPolicy.REQUIRED),
            ArmResourceType.resourceGroup(INSIGHTS, "components", LocationPolicy.REQUIRED),
            ArmResourceType.resourceGroup(INSIGHTS, "metricAlerts", LocationPolicy.GLOBAL)
                .withName(METRIC_ALERT_NAME),
            ArmResourceType.resourceGroup(INSIGHTS, "actionGroups", LocationPolicy.REQUIRED)
                .withName(ACTION_GROUP_NAME),
            new ArmResourceType(INSIGHTS, "diagnosticSettings", ArmScopeKind.EXTENSION, LocationPolicy.OPTIONAL))),
        new ArmSurface(OPERATIONAL_INSIGHTS, ArmLane.PROVIDER_SERVICE, List.of(
            ArmResourceType.resourceGroup(OPERATIONAL_INSIGHTS, "workspaces", LocationPolicy.REQUIRED)
                .withName(WORKSPACE_NAME))),
        new ArmSurface(OPERATIONS_MANAGEMENT, ArmLane.PROVIDER_SERVICE, List.of(
            ArmResourceType.resourceGroup(OPERATIONS_MANAGEMENT, "solutions", LocationPolicy.REQUIRED))));

    @Override
    public List<ArmSurface> armSurfaces() {
        return SURFACES;
    }
}
