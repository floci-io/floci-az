package io.floci.az.core.docker;

import java.util.regex.Pattern;

/**
 * The {@code JAVA_ARGS} of an Artemis broker with a chosen heap. The variable replaces the whole default of the
 * image's {@code artemis.profile}, so this repeats the default of Artemis 2.57.0 with only the heap changed.
 */
public final class ArtemisJavaArgs {

    private static final String BEFORE_HEAP = "-XX:AutoBoxCacheMax=20000 -XX:+PrintClassHistogram -XX:+UseG1GC "
            + "-XX:+UseStringDeduplication";

    private static final String AFTER_HEAP = "-Dhawtio.disableProxy=true -Dhawtio.realm=activemq "
            + "-Dhawtio.offline=true "
            + "-Dhawtio.rolePrincipalClasses=org.apache.activemq.artemis.spi.core.security.jaas.RolePrincipal "
            + "-Dhawtio.http.strictTransportSecurity=max-age=31536000;includeSubDomains;preload "
            + "-Djolokia.policyLocation=classpath:jolokia-access.xml -Dlog4j2.disableJmx=true "
            + "--add-opens java.base/jdk.internal.misc=ALL-UNNAMED";

    private static final Pattern HEAP_SIZE = Pattern.compile("[1-9][0-9]*[kKmMgG]");

    private ArtemisJavaArgs() {
    }

    /** {@code heap} is a JVM size such as {@code 384m}; it is both the initial and the maximum heap. */
    public static String withHeap(String heap) {
        if (!HEAP_SIZE.matcher(heap).matches()) {
            throw new IllegalArgumentException(
                    "Invalid artemis-heap '" + heap + "': expected a JVM size such as 384m or 1g");
        }
        return BEFORE_HEAP + " -Xms" + heap + " -Xmx" + heap + " " + AFTER_HEAP;
    }
}
