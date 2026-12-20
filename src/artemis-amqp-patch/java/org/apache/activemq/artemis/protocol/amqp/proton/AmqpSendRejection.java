package org.apache.activemq.artemis.protocol.amqp.proton;

import org.apache.activemq.artemis.protocol.amqp.exceptions.ActiveMQAMQPException;
import org.apache.qpid.proton.amqp.messaging.Rejected;
import org.apache.qpid.proton.amqp.transport.ErrorCondition;
import org.apache.qpid.proton.engine.Delivery;

/**
 * Rejects a send that the broker refused with one of Azure's own error conditions, with that
 * condition.
 *
 * <p>A broker plugin refuses a send by throwing an {@link ActiveMQAMQPException} that names the
 * condition, for example {@code com.microsoft:server-busy}. Artemis rejects a failed send with its
 * own condition, {@code failed} for most errors, which no Azure SDK knows: the client reports an
 * error it does not retry. Azure's conditions are the ones the SDKs act on, so a send refused with
 * one is rejected with it. Stock Artemis raises no condition of Azure's, so every other failed send
 * keeps the broker's own outcome.
 */
public final class AmqpSendRejection {

   /** The namespace of Azure's own error conditions. */
   private static final String AZURE_CONDITION_PREFIX = "com.microsoft:";

   private AmqpSendRejection() {
   }

   /**
    * Rejects and settles {@code delivery} if {@code failure} names an Azure condition.
    *
    * @return false if it names none, and the broker's own outcome applies
    */
   public static boolean reject(AMQPConnectionContext connection, ProtonAbstractReceiver receiver,
                                Delivery delivery, Exception failure) {
      Rejected rejected = rejection(failure);
      if (rejected == null) {
         return false;
      }
      connection.runNow(() -> {
         delivery.disposition(rejected);
         receiver.settle(delivery);
         connection.flush();
      });
      return true;
   }

   /** The outcome for a send that failed with {@code failure}, or null if it names no Azure condition. */
   static Rejected rejection(Exception failure) {
      if (!(failure instanceof ActiveMQAMQPException refused) || refused.getAmqpError() == null
         || !refused.getAmqpError().toString().startsWith(AZURE_CONDITION_PREFIX)) {
         return null;
      }
      Rejected rejected = new Rejected();
      rejected.setError(new ErrorCondition(refused.getAmqpError(), refused.getMessage()));
      return rejected;
   }
}
