package io.floci.az.services.redis;

import io.floci.az.config.EmulatorConfig;
import io.floci.az.core.docker.ContainerBuilder;
import io.floci.az.core.docker.ContainerLifecycleManager;
import io.floci.az.core.docker.ContainerLifecycleManager.ExecResult;
import io.floci.az.core.docker.PortAllocator;
import io.floci.az.core.tls.SidecarCertificates;
import io.floci.az.services.redis.RedisModels.RedisCache;
import io.floci.az.testing.CapturedLogs;
import io.floci.core.docker.ContainerDetector;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class RedisCacheManagerAccessKeysTest {

    private final CapturedLogs logs = new CapturedLogs(RedisCacheManager.class);

    private ContainerLifecycleManager containers;
    private RedisCache cache;

    @BeforeEach
    void setUp() {
        containers = mock(ContainerLifecycleManager.class);
        cache = new RedisCache();
        cache.setName("cache");
        cache.setContainerId("redis");
        cache.setPrimaryKey("new-primary");
        cache.setSecondaryKey("new-secondary");
    }

    @AfterEach
    void stopCapturing() {
        logs.close();
    }

    @Test
    void bothKeysAreAppliedWithTheKeyTheServerStillTakes() {
        apply(new ExecResult(0, "OK\n"));

        verify(containers).execInContainerWithin(any(), eq("redis"), eq("redis-cli"), eq("-a"), eq("old-primary"),
                eq("--no-auth-warning"), eq("ACL"), eq("SETUSER"), eq("default"), eq("on"), eq("resetpass"),
                eq(">new-primary"), eq(">new-secondary"), eq("~*"), eq("+@all"));
        assertEquals(List.of(), logs.messages());
    }

    @Test
    void anErrorReplyIsLoggedThoughRedisCliExitsWithZero() {
        apply(new ExecResult(0, "NOAUTH Authentication required.\n\n"));

        assertEquals(1, logs.messages().size());
        assertTrue(logs.messages().getFirst().contains("NOAUTH Authentication required."), logs.messages().getFirst());
    }

    @Test
    void anUpdateThatDoesNotFinishIsNotReportedAsRejected() {
        apply(new ExecResult(-1, ""));

        assertEquals(List.of("Redis cache cache did not answer in time, so its access keys may not be applied"),
                logs.messages());
    }

    @Test
    void aReplyThatQuotesTheRuleDoesNotPutTheKeyInTheLog() {
        apply(new ExecResult(0, "ERR Error in ACL SETUSER modifier '>new-secondary': Syntax error\n"));

        assertEquals(1, logs.messages().size());
        assertFalse(logs.messages().getFirst().contains("new-secondary"), logs.messages().getFirst());
    }

    private void apply(ExecResult result) {
        when(containers.execInContainerWithin(any(), eq("redis"), any(String[].class))).thenReturn(result);
        new RedisCacheManager(mock(ContainerBuilder.class), containers, mock(ContainerDetector.class),
                mock(PortAllocator.class), mock(SidecarCertificates.class), mock(EmulatorConfig.class))
                .applyAccessKeys(cache, "old-primary");
    }
}
