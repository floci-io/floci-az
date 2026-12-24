package io.floci.az.services.eventhub;

import java.util.ArrayList;
import java.util.List;

/**
 * The broker objects one event hub consists of, as data. {@link ArtemisConfigGenerator} builds it, writes it into
 * broker.xml for the hubs a broker starts with, and {@link EventHubNamespaceManager} applies the difference between
 * two of them to a running broker, so a hub has the same objects whichever way it reached the broker.
 *
 * @param queues  the queues with the address each is bound to; an address exists because a queue names it
 * @param diverts the diverts that take an event from a sender address to the consumer group queues
 */
record HubTopology(List<Queue> queues, List<Divert> diverts) {

    /** The objects of a hub that is not on the broker. */
    static final HubTopology NONE = new HubTopology(List.of(), List.of());

    HubTopology {
        queues = List.copyOf(queues);
        diverts = List.copyOf(diverts);
    }

    /**
     * A queue and its address.
     *
     * @param address       the address the queue is bound to
     * @param name          the queue name
     * @param multicast     whether the address routes to every queue ({@code MULTICAST}) or to one ({@code ANYCAST})
     * @param durable       whether the queue is durable
     * @param consumerGroup whether consumers read events from it: such a queue is non-destructive, and the retention
     *                      plugin removes its events
     */
    record Queue(String address, String name, boolean multicast, boolean durable, boolean consumerGroup) {

        String routingType() {
            return multicast ? "MULTICAST" : "ANYCAST";
        }
    }

    /**
     * An exclusive divert.
     *
     * @param name              the divert name, unique on the broker
     * @param address           the address it takes messages from
     * @param forwardingAddress the address it sends them to
     * @param filter            the selector a message must match, or null for every message
     */
    record Divert(String name, String address, String forwardingAddress, String filter) {
    }

    /** The addresses, in the order the queues name them. */
    List<String> addresses() {
        return queues.stream().map(Queue::address).distinct().toList();
    }

    List<Queue> queuesAt(String address) {
        return queues.stream().filter(queue -> queue.address().equals(address)).toList();
    }

    List<String> consumerGroupQueues() {
        return queues.stream().filter(Queue::consumerGroup).map(Queue::name).toList();
    }

    /** What this topology has and {@code other} does not. */
    HubTopology minus(HubTopology other) {
        List<Queue> onlyQueues = new ArrayList<>(queues);
        onlyQueues.removeAll(other.queues);
        List<Divert> onlyDiverts = new ArrayList<>(diverts);
        onlyDiverts.removeAll(other.diverts);
        return new HubTopology(onlyQueues, onlyDiverts);
    }
}
