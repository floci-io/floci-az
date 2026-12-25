package org.apache.activemq.artemis.protocol.amqp.proton;

import org.apache.activemq.artemis.api.core.ActiveMQPropertyConversionException;
import org.apache.activemq.artemis.api.core.Message;
import org.apache.activemq.artemis.api.core.SimpleString;
import org.apache.activemq.artemis.core.paging.PagingStore;
import org.apache.activemq.artemis.protocol.amqp.broker.AMQPMessage;
import org.apache.qpid.proton.amqp.messaging.Modified;
import org.apache.qpid.proton.amqp.messaging.Rejected;
import org.apache.qpid.proton.amqp.transport.ErrorCondition;

import java.util.Date;
import java.util.List;
import java.util.Map;

/**
 * Applies Azure settlement properties to the message before Artemis reroutes or redelivers it:
 * dead-letter metadata from a rejected outcome, and abandon's properties to modify from a
 * modified outcome's message annotations.
 */
public final class ServiceBusDeadLetterSupport {

   private static final List<String> SYSTEM_PROPERTIES = List.of("DeadLetterReason", "DeadLetterErrorDescription");

   private ServiceBusDeadLetterSupport() {
   }

   public static void apply(Message message, Rejected rejected)
      throws ActiveMQPropertyConversionException {
      ErrorCondition error = rejected.getError();
      if (error != null) {
         applyProperties(message, error.getInfo(), true);
      }
   }

   public static void apply(Message message, Modified modified)
      throws ActiveMQPropertyConversionException {
      // An AMQP message keeps native AMQP values (timestamps, UUIDs) in its application properties,
      // so abandon redelivers them with the type the client sent, as Azure does.
      applyProperties(message, modified.getMessageAnnotations(), !(message instanceof AMQPMessage));
   }

   static void applyProperties(Message message, Map<?, ?> properties, boolean convert)
      throws ActiveMQPropertyConversionException {
      if (properties == null) {
         return;
      }

      for (Object rawEntry : properties.entrySet()) {
         Map.Entry<?, ?> entry = (Map.Entry<?, ?>) rawEntry;
         Object value = entry.getValue();
         message.putObjectProperty(targetName(message, entry.getKey().toString()),
            convert ? compatiblePropertyValue(value) : value);
      }
      // Reencoding resets AMQPStandardMessage's cached estimate. QueueImpl.refDown
      // later releases the new estimate, so keep its existing paging owner in balance.
      int previousEstimate = message.getMemoryEstimate();
      message.reencode();
      if (message.getRefCount() > 0 && message.getOwner() instanceof PagingStore owner) {
         owner.addSize(message.getMemoryEstimate() - previousEstimate, false);
      }
   }

   private static String targetName(Message message, String name) {
      String systemName = SYSTEM_PROPERTIES.stream().filter(name::equalsIgnoreCase).findFirst().orElse(null);
      for (SimpleString existing : List.copyOf(message.getPropertyNames())) {
         if (existing.toString().equalsIgnoreCase(name)) {
            if (systemName == null) {
               return existing.toString();
            }
            message.removeProperty(existing);
         }
      }
      return systemName == null ? name : systemName;
   }

   private static Object compatiblePropertyValue(Object value) {
      if (value == null || value instanceof Boolean || value instanceof Byte
         || value instanceof Short || value instanceof Integer || value instanceof Long
         || value instanceof Float || value instanceof Double || value instanceof String
         || value instanceof SimpleString || value instanceof byte[]) {
         return value;
      }
      if (value instanceof Date date) {
         return date.toInstant().toString();
      }
      return value.toString();
   }
}
