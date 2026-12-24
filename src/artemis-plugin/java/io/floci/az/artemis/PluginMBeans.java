package io.floci.az.artemis;

import org.apache.activemq.artemis.core.server.ActiveMQServer;

import javax.management.JMException;
import javax.management.MBeanServer;
import javax.management.ObjectName;
import java.lang.management.ManagementFactory;

/** Registers a broker plugin as an MBean, which floci-az calls over Jolokia. */
final class PluginMBeans {

    private PluginMBeans() {
    }

    static void register(ActiveMQServer server, Object plugin, String name) {
        try {
            ObjectName objectName = new ObjectName(name);
            MBeanServer mBeanServer = mBeanServer(server);
            if (mBeanServer.isRegistered(objectName)) {
                mBeanServer.unregisterMBean(objectName);
            }
            mBeanServer.registerMBean(plugin, objectName);
        } catch (JMException e) {
            throw new IllegalStateException("Could not register the MBean " + name, e);
        }
    }

    static void unregister(ActiveMQServer server, String name) throws JMException {
        ObjectName objectName = new ObjectName(name);
        MBeanServer mBeanServer = mBeanServer(server);
        if (mBeanServer.isRegistered(objectName)) {
            mBeanServer.unregisterMBean(objectName);
        }
    }

    private static MBeanServer mBeanServer(ActiveMQServer server) {
        MBeanServer own = server.getMBeanServer();
        return own == null ? ManagementFactory.getPlatformMBeanServer() : own;
    }
}
