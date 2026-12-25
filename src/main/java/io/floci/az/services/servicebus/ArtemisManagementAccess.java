package io.floci.az.services.servicebus;

/**
 * The {@code management.xml} of the Service Bus and Event Hubs brokers. The one the image writes refuses every operation
 * on the MBeans of floci-az's own plugins, which both services change over Jolokia while the broker runs.
 */
public final class ArtemisManagementAccess {

    public static final String CONTAINER_PATH = "/var/lib/artemis-instance/etc-override/management.xml";

    public static final String XML = """
            <?xml version="1.0" encoding="UTF-8"?>
            <management-context xmlns="http://activemq.apache.org/schema">
              <authorisation>
                <allowlist>
                  <entry domain="hawtio"/>
                </allowlist>
                <default-access>
                  <access method="list*" roles="amq"/>
                  <access method="get*" roles="amq"/>
                  <access method="is*" roles="amq"/>
                </default-access>
                <role-access>
                  <match domain="org.apache.activemq.artemis">
                    <access method="*" roles="amq"/>
                  </match>
                  <match domain="io.floci.az.artemis">
                    <access method="*" roles="amq"/>
                  </match>
                </role-access>
              </authorisation>
            </management-context>
            """;

    private ArtemisManagementAccess() {
    }
}
