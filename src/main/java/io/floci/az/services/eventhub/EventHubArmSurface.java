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
    static final String EVENT_HUBS = "namespaces/eventhubs";
    static final String CONSUMER_GROUPS = "namespaces/eventhubs/consumergroups";
    static final String EVENT_HUB_RULES = "namespaces/eventhubs/authorizationRules";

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

    /**
     * 1 to 256 letters, digits, periods, hyphens and underscores, starting and ending with a letter or digit: the rule
     * azurerm validates {@code azurerm_eventhub.name} with. It is checked in every mode, because the name becomes part
     * of the broker's addresses and of its plugins' settings, where another character would change their meaning.
     */
    static final NameRule EVENT_HUB_NAME = new NameRule(1, 256,
        Pattern.compile("[a-zA-Z0-9](?:[-._a-zA-Z0-9]{0,254}[a-zA-Z0-9])?"),
        "InvalidResourceName",
        "The resource name '%s' is invalid: an event hub name is 1 to 256 letters, digits, periods, hyphens and "
            + "underscores, and starts and ends with a letter or digit.").inEveryMode();

    /** The same rule up to 50 characters, or {@code $Default}; checked in every mode for the same reason. */
    static final NameRule CONSUMER_GROUP_NAME = new NameRule(1, 50,
        Pattern.compile("(?i:\\$Default)|[a-zA-Z0-9](?:[-._a-zA-Z0-9]{0,48}[a-zA-Z0-9])?"),
        "InvalidResourceName",
        "The resource name '%s' is invalid: a consumer group name is 1 to 50 letters, digits, periods, hyphens and "
            + "underscores, and starts and ends with a letter or digit.").inEveryMode();

    private static final List<ArmSurface> SURFACES = List.of(
        new ArmSurface(NAMESPACE, ArmLane.FILTER, List.of(
            ArmResourceType.resourceGroup(NAMESPACE, NAMESPACES, LocationPolicy.REQUIRED)
                .withName(NAMESPACE_NAME)
                .withGlobalName(NAMESPACE_DNS_NAME),
            ArmResourceType.child(NAMESPACE, NAMESPACE_RULES),
            ArmResourceType.child(NAMESPACE, NETWORK_RULE_SETS),
            ArmResourceType.child(NAMESPACE, EVENT_HUBS).withName(EVENT_HUB_NAME),
            ArmResourceType.child(NAMESPACE, CONSUMER_GROUPS).withName(CONSUMER_GROUP_NAME),
            ArmResourceType.child(NAMESPACE, EVENT_HUB_RULES))));

    @Override
    public List<ArmSurface> armSurfaces() {
        return SURFACES;
    }
}
