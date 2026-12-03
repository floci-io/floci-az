package io.floci.az.services.iothub.mqtt;

/**
 * One incarnation of a hub: deleting a hub and creating it again under the same name makes another, so nothing the
 * deleted one held, its broker and its sessions included, carries over.
 *
 * @param cloud       the cloud the hub lives in, which its device registry is kept by
 * @param name        the hub name, unique across the clouds
 * @param incarnation the hub's incarnation, chosen when it was created
 */
public record IotHubRef(String cloud, String name, int incarnation) {
}
