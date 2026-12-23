package io.floci.az.artemis;

/** Changes the queues {@link EventHubRetentionPlugin} removes events from while the broker runs. */
public interface EventHubRetentionPluginMBean {

    /** Adds queues or changes their retention, in the form of the plugin's property: {@code queue=millis,queue=millis}. */
    void configure(String retention);

    /** Forgets queues: their names, separated by commas. */
    void remove(String queues);
}
