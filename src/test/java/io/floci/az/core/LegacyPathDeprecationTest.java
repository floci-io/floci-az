package io.floci.az.core;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LegacyPathDeprecationTest {

    @Test
    void eachPathWarnsOnlyOnTheFirstCall() {
        LegacyPathDeprecation deprecation = new LegacyPathDeprecation();

        assertFalse(deprecation.hasWarned("/_admin/reset"));
        assertTrue(deprecation.warnOnce("/_admin/reset", "POST /_floci/state/reset"));
        assertFalse(deprecation.warnOnce("/_admin/reset", "POST /_floci/state/reset"));
        assertFalse(deprecation.warnOnce("/_admin/reset", "POST /_floci/state/reset"));
        assertTrue(deprecation.hasWarned("/_admin/reset"));

        assertTrue(deprecation.warnOnce("/_admin/policy/evaluations", "the Activity Log"));
    }
}
