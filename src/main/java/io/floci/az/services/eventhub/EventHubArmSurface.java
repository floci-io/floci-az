package io.floci.az.services.eventhub;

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

/** The ARM resource types {@link EventHubHandler} serves through {@link EventHubArmService}. */
@ApplicationScoped
public class EventHubArmSurface implements ArmSurfaceProvider {

    static final String NAMESPACE = "Microsoft.EventHub";

    static final String NAMESPACES = "namespaces";
    static final String NAMESPACE_RULES = "namespaces/authorizationRules";
    static final String NETWORK_RULE_SETS = "namespaces/networkRuleSets";

    /**
     * 6 to 50 letters, digits and hyphens, starting with a letter and ending with a letter or digit: the rule azurerm
     * validates {@code azurerm_eventhub_namespace.name} with ({@code validate/eventhub_names.go}). The spec's
     * {@code NamespaceNameParameter} ({@code common/v1/definitions.json}) has the same first and last character
     * rules, with {@code minLength} 6 and {@code maxLength} 50.
     */
    static final NameRule NAMESPACE_NAME = new NameRule(6, 50,
        Pattern.compile("[a-zA-Z][-a-zA-Z0-9]{4,48}[a-zA-Z0-9]"),
        "InvalidResourceName",
        "The resource name '%s' is invalid: an Event Hubs namespace name is 6 to 50 letters, digits and hyphens, "
            + "starts with a letter and ends with a letter or digit.");

    /**
     * A namespace name is a global DNS label under {@code servicebus.windows.net}, which Event Hubs and Service Bus
     * namespaces share. No public source gives Azure's create-conflict answer, so ARM's generic {@code Conflict}
     * stands in, as for Service Bus.
     */
    static final GlobalName NAMESPACE_DNS_NAME = new GlobalName(CloudSuffix.SERVICEBUS, 409, "Conflict",
        "The namespace name '%s' is already in use.");

    private static final List<ArmSurface> SURFACES = List.of(
        new ArmSurface(NAMESPACE, ArmLane.FILTER, List.of(
            ArmResourceType.resourceGroup(NAMESPACE, NAMESPACES, LocationPolicy.REQUIRED)
                .withName(NAMESPACE_NAME)
                .withGlobalName(NAMESPACE_DNS_NAME),
            ArmResourceType.child(NAMESPACE, NAMESPACE_RULES),
            ArmResourceType.child(NAMESPACE, NETWORK_RULE_SETS))));

    @Override
    public List<ArmSurface> armSurfaces() {
        return SURFACES;
    }
}
