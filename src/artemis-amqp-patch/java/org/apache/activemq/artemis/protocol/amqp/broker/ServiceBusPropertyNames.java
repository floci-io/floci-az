package org.apache.activemq.artemis.protocol.amqp.broker;

import org.apache.activemq.artemis.api.core.SimpleString;

import java.util.Map;
import java.util.Set;

final class ServiceBusPropertyNames {
   private static final Set<String> SYSTEM_IDENTIFIERS = Set.of("JMSCorrelationID", "JMSType", "JMSXGroupID");

   private ServiceBusPropertyNames() {
   }

   static Object find(Map<String, Object> properties, SimpleString key) {
      String name = key.toString();
      if (!SYSTEM_IDENTIFIERS.contains(name)) {
         for (Map.Entry<String, Object> property : properties.entrySet()) {
            if (name.equalsIgnoreCase(property.getKey())) {
               return property.getValue();
            }
         }
      }
      return null;
   }
}
