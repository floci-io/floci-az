package io.floci.az.core;

import jakarta.enterprise.context.ApplicationScoped;
import org.jboss.logging.Logger;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Logs one deprecation warning per legacy control-plane path per process, naming what replaces it, so a client still
 * calling {@code /_admin/*} hears about it once instead of on every request. The paths keep
 * answering exactly as before.
 */
@ApplicationScoped
public class LegacyPathDeprecation {

    private static final Logger LOG = Logger.getLogger(LegacyPathDeprecation.class);

    private final Set<String> warned = ConcurrentHashMap.newKeySet();

    /**
     * Warns that {@code path} is deprecated the first time it is called.
     *
     * @return true when this call logged the warning, false when it had been logged already
     */
    public boolean warnOnce(String path, String replacement) {
        if (!warned.add(path)) {
            return false;
        }
        LOG.warnv("{0} is deprecated and will be removed in a future release; use {1} instead", path, replacement);
        return true;
    }

    /** Whether the warning for {@code path} has been logged in this process. */
    public boolean hasWarned(String path) {
        return warned.contains(path);
    }
}
