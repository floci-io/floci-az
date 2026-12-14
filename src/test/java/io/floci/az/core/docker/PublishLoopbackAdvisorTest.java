package io.floci.az.core.docker;

import io.floci.az.config.EmulatorConfig;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class PublishLoopbackAdvisorTest {

    private EmulatorConfig config;

    @BeforeEach
    void setUp() {
        config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.docker().dockerHost()).thenReturn("unix:///tmp/docker.sock");
    }

    private PublishLoopbackAdvisor.Outcome outcome() {
        return new PublishLoopbackAdvisor(config).outcome();
    }

    @Test
    void offByDefault() {
        assertEquals(PublishLoopbackAdvisor.Outcome.OFF, outcome());
    }

    @Test
    void aLocalDaemonPublishesOnLoopback() {
        when(config.docker().publishLoopback()).thenReturn(true);

        assertEquals(PublishLoopbackAdvisor.Outcome.LOOPBACK, outcome());
    }

    @Test
    void aRemoteDaemonIsReportedAsIgnoringTheSetting() {
        when(config.docker().publishLoopback()).thenReturn(true);
        when(config.docker().dockerHost()).thenReturn("tcp://docker:2375");

        assertEquals(PublishLoopbackAdvisor.Outcome.REMOTE_DAEMON, outcome());
    }
}
