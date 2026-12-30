package io.floci.az.core.docker;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.async.ResultCallback;
import com.github.dockerjava.api.command.ExecCreateCmd;
import com.github.dockerjava.api.command.ExecStartCmd;
import com.github.dockerjava.api.model.Frame;
import com.github.dockerjava.api.model.StreamType;
import io.floci.az.config.EmulatorConfig;
import io.floci.az.core.docker.ContainerLifecycleManager.ExecResult;
import io.floci.core.docker.ContainerDetector;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.RETURNS_SELF;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ContainerLifecycleManagerExecTest {

    private DockerClient dockerClient;
    private ExecCreateCmd create;
    private ExecStartCmd start;
    private ContainerLifecycleManager manager;

    @BeforeEach
    void setUp() {
        dockerClient = mock(DockerClient.class, RETURNS_DEEP_STUBS);
        create = mock(ExecCreateCmd.class, RETURNS_SELF);
        start = mock(ExecStartCmd.class);
        when(dockerClient.execCreateCmd("container-id")).thenReturn(create);
        when(create.exec()).thenReturn(mock(RETURNS_DEEP_STUBS));
        when(create.exec().getId()).thenReturn("exec-id");
        when(dockerClient.execStartCmd("exec-id")).thenReturn(start);
        manager = new ContainerLifecycleManager(dockerClient, mock(ImageCacheService.class),
                mock(ContainerDetector.class), mock(EmulatorConfig.class));
    }

    @Test
    void theResultHoldsBothStreamsInOrderAndTheExitCode() {
        answerWith(true, new Frame(StreamType.STDOUT, bytes("one\n")), new Frame(StreamType.STDERR, bytes("two\n")),
                new Frame(StreamType.STDOUT, bytes("three\n")));
        when(dockerClient.inspectExecCmd("exec-id").exec().getExitCodeLong()).thenReturn(3L);

        ExecResult result = manager.execInContainer("container-id", List.of("PGPASSWORD=secret"), "psql", "-l");

        assertEquals(new ExecResult(3, "one\ntwo\nthree\n"), result);
        assertTrue(result.finished());
        verify(create).withCmd("psql", "-l");
        verify(create).withEnv(List.of("PGPASSWORD=secret"));
    }

    @Test
    void aCommandThatOutlivesTheWaitIsUnfinished() {
        answerWith(false, new Frame(StreamType.STDOUT, bytes("partial")));

        ExecResult result = manager.execInContainerWithin(Duration.ofSeconds(1), "container-id", "sleep", "60");

        assertFalse(result.finished());
        assertEquals("partial", result.output());
    }

    private void answerWith(boolean completes, Frame... frames) {
        when(start.exec(any())).thenAnswer(call -> {
            ResultCallback<Frame> callback = call.getArgument(0);
            for (Frame frame : frames) {
                callback.onNext(frame);
            }
            if (completes) {
                callback.onComplete();
            }
            return callback;
        });
    }

    private static byte[] bytes(String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }
}
