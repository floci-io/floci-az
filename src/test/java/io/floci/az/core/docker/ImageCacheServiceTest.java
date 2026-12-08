package io.floci.az.core.docker;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.command.InspectImageCmd;
import com.github.dockerjava.api.command.PullImageCmd;
import com.github.dockerjava.api.command.PullImageResultCallback;
import com.github.dockerjava.api.exception.DockerClientException;
import com.github.dockerjava.api.exception.DockerException;
import com.github.dockerjava.api.exception.InternalServerErrorException;
import com.github.dockerjava.api.exception.NotFoundException;
import com.github.dockerjava.api.exception.UnauthorizedException;
import io.floci.az.config.EmulatorConfig;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ImageCacheServiceTest {

    private static final String IMAGE = "mcr.microsoft.com/azure-storage/azurite:latest";

    @Test
    void succeedsOnFirstAttempt() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        ImageCacheService.runWithRetry(IMAGE, 3, 1L, calls::incrementAndGet);
        assertEquals(1, calls.get());
    }

    @Test
    void retriesOnTransient500AndSucceeds() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        ImageCacheService.runWithRetry(IMAGE, 3, 1L, () -> {
            int attempt = calls.incrementAndGet();
            if (attempt < 3) {
                throw new InternalServerErrorException(
                        "Status 500: {\"message\":\"toomanyrequests: Rate exceeded\"}");
            }
        });
        assertEquals(3, calls.get());
    }

    @Test
    void exhaustsAttemptsAndRethrowsLast500() {
        AtomicInteger calls = new AtomicInteger();
        InternalServerErrorException ex = assertThrows(InternalServerErrorException.class,
                () -> ImageCacheService.runWithRetry(IMAGE, 3, 1L, () -> {
                    calls.incrementAndGet();
                    throw new InternalServerErrorException("backend unavailable");
                }));
        assertEquals(3, calls.get());
        assertTrue(ex.getMessage().contains("backend unavailable"));
    }

    @Test
    void doesNotRetryOnNotFound() {
        AtomicInteger calls = new AtomicInteger();
        assertThrows(NotFoundException.class,
                () -> ImageCacheService.runWithRetry(IMAGE, 3, 1L, () -> {
                    calls.incrementAndGet();
                    throw new NotFoundException("manifest unknown");
                }));
        assertEquals(1, calls.get());
    }

    @Test
    void doesNotRetryOnUnauthorized() {
        AtomicInteger calls = new AtomicInteger();
        assertThrows(UnauthorizedException.class,
                () -> ImageCacheService.runWithRetry(IMAGE, 3, 1L, () -> {
                    calls.incrementAndGet();
                    throw new UnauthorizedException("denied");
                }));
        assertEquals(1, calls.get());
    }

    @Test
    void doesNotRetryOnGenericDockerException() {
        AtomicInteger calls = new AtomicInteger();
        assertThrows(DockerException.class,
                () -> ImageCacheService.runWithRetry(IMAGE, 3, 1L, () -> {
                    calls.incrementAndGet();
                    throw new DockerException("connection refused", -1);
                }));
        assertEquals(1, calls.get());
    }

    @Test
    void retriesOnPullWrapperDockerClientExceptionAndSucceeds() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        ImageCacheService.runWithRetry(IMAGE, 3, 1L, () -> {
            if (calls.incrementAndGet() < 2) {
                throw new DockerClientException(
                        "Could not pull image: toomanyrequests: Rate exceeded");
            }
        });
        assertEquals(2, calls.get());
    }

    @Test
    void doesNotRetryOnNonPullDockerClientException() {
        AtomicInteger calls = new AtomicInteger();
        assertThrows(DockerClientException.class,
                () -> ImageCacheService.runWithRetry(IMAGE, 3, 1L, () -> {
                    calls.incrementAndGet();
                    throw new DockerClientException("container start failed: exit 137");
                }));
        assertEquals(1, calls.get());
    }

    @Test
    void propagatesInterrupted() {
        AtomicInteger calls = new AtomicInteger();
        assertThrows(InterruptedException.class,
                () -> ImageCacheService.runWithRetry(IMAGE, 3, 1L, () -> {
                    calls.incrementAndGet();
                    throw new InterruptedException("interrupted mid-pull");
                }));
        assertEquals(1, calls.get());
    }

    @Test
    void anUntaggedImageIsPulledAsLatest() {
        assertEquals("tinkerpop/gremlin-server:latest", ImageCacheService.withDefaultTag("tinkerpop/gremlin-server"));
        assertEquals("localhost:5000/tool:latest", ImageCacheService.withDefaultTag("localhost:5000/tool"));
    }

    @Test
    void aTaggedOrDigestImageIsLeftAsIs() {
        assertEquals("mongo:7", ImageCacheService.withDefaultTag("mongo:7"));
        assertEquals("localhost:5000/tool:1.2", ImageCacheService.withDefaultTag("localhost:5000/tool:1.2"));
        String digest = "alpine@sha256:f59abe656b692d901e184be3445e084786602108599d2a51d229c0f5a48c71bf";
        assertEquals(digest, ImageCacheService.withDefaultTag(digest));
    }

    @Test
    void aFullImageIdIsLeftAsIs() {
        String id = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";
        assertEquals(id, ImageCacheService.withDefaultTag(id));
        assertEquals("sha256:" + id, ImageCacheService.withDefaultTag("sha256:" + id));
    }

    @Test
    void aPullTimeoutIsNotRetried() {
        AtomicInteger calls = new AtomicInteger();
        assertThrows(DockerClientException.class,
                () -> ImageCacheService.runWithRetry(IMAGE, 3, 1L, () -> {
                    calls.incrementAndGet();
                    throw new DockerClientException("Timed out after 5 minutes pulling image: " + IMAGE);
                }));
        assertEquals(1, calls.get());
    }

    @Test
    void aPullThatDoesNotCompleteInTimeFailsAndIsNotCached() throws Exception {
        DockerClient docker = mock(DockerClient.class);
        InspectImageCmd inspect = mock(InspectImageCmd.class);
        when(docker.inspectImageCmd("tinkerpop/gremlin-server:latest")).thenReturn(inspect);
        when(inspect.exec()).thenThrow(new NotFoundException("no such image"));
        PullImageCmd pull = mock(PullImageCmd.class);
        PullImageResultCallback callback = mock(PullImageResultCallback.class);
        when(docker.pullImageCmd("tinkerpop/gremlin-server:latest")).thenReturn(pull);
        when(pull.withAuthConfig(any())).thenReturn(pull);
        when(pull.exec(any())).thenReturn(callback);
        when(callback.awaitCompletion(ImageCacheService.PULL_TIMEOUT_MINUTES, TimeUnit.MINUTES)).thenReturn(false);
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.docker().registryCredentials()).thenReturn(List.of());
        ImageCacheService service = new ImageCacheService(docker, config);

        DockerClientException first = assertThrows(DockerClientException.class,
                () -> service.ensureImageExists("tinkerpop/gremlin-server"));
        assertTrue(first.getMessage().startsWith("Timed out after 5 minutes pulling image: "), first.getMessage());
        assertThrows(DockerClientException.class, () -> service.ensureImageExists("tinkerpop/gremlin-server"));
        verify(docker, times(2)).pullImageCmd("tinkerpop/gremlin-server:latest");
    }
}
