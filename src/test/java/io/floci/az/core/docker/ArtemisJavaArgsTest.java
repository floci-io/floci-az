package io.floci.az.core.docker;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ArtemisJavaArgsTest {

    @Test
    void theHeapIsBothTheInitialAndTheMaximumSize() {
        List<String> args = List.of(ArtemisJavaArgs.withHeap("384m").split(" "));

        assertEquals(List.of("-Xms384m", "-Xmx384m"),
                args.stream().filter(arg -> arg.startsWith("-Xm")).toList());
        assertTrue(args.contains("-Djolokia.policyLocation=classpath:jolokia-access.xml"));
    }

    @Test
    void aValueThatIsNotAHeapSizeIsRefused() {
        for (String heap : List.of("", "384", "384mb", "0m", "384m -version")) {
            assertThrows(IllegalArgumentException.class, () -> ArtemisJavaArgs.withHeap(heap), heap);
        }
    }
}
