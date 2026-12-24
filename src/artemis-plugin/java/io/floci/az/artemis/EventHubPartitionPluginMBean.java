package io.floci.az.artemis;

/** Changes the hubs {@link EventHubPartitionPlugin} assigns partitions for while the broker runs. */
public interface EventHubPartitionPluginMBean {

    /** Adds hubs or changes their partition count, in the form of the plugin's property: {@code eh1:4,eh2:2}. */
    void configure(String entities);

    /**
     * Forgets a hub, its streams included: a hub created again under the name starts at sequence number 0. Waits for
     * the sends that already have a number.
     */
    void remove(String hub);
}
