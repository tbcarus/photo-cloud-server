package ru.tbcarus.photocloudserver.service.upload;

import org.junit.jupiter.api.Test;
import ru.tbcarus.photocloudserver.repository.UploadSessionRepository;
import ru.tbcarus.photocloudserver.repository.UploadSessionRepository.ScanKey;

import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

import static org.assertj.core.api.Assertions.*;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class UploadFinalizationQueueTest {
    private ScanKey key(UUID id) {
        ScanKey key = mock(ScanKey.class);
        when(key.getId()).thenReturn(id);
        when(key.getTime()).thenReturn(Instant.now());
        return key;
    }

    @Test void signalAtLastEmptyQueryCannotBeLostAndIdleDoesNotPoll() throws Exception {
        UploadSessionRepository repository = mock(UploadSessionRepository.class);
        UploadSessionLocks locks = new UploadSessionLocks();
        ScanKey key = key(UUID.randomUUID());
        AtomicBoolean pending = new AtomicBoolean(), first = new AtomicBoolean(true);
        CountDownLatch lastRead = new CountDownLatch(1), release = new CountDownLatch(1), ran = new CountDownLatch(1);
        when(repository.finalizingUpper()).thenAnswer(call -> {
            if (first.compareAndSet(true, false)) {
                lastRead.countDown();
                assertThat(release.await(5, TimeUnit.SECONDS)).isTrue();
                return Optional.empty();
            }
            return pending.get() ? Optional.of(key) : Optional.empty();
        });
        when(repository.finalizingKeys(any(), any(), any(), any(), anyInt())).thenAnswer(call -> List.of(key));
        UploadFinalizationQueue queue = new UploadFinalizationQueue(repository, locks, 1, id -> {
            pending.set(false); ran.countDown();
        });
        try {
            queue.signal();
            assertThat(lastRead.await(5, TimeUnit.SECONDS)).isTrue();
            pending.set(true);
            for (int i = 0; i < 100; i++) queue.signal();
            release.countDown();
            assertThat(ran.await(5, TimeUnit.SECONDS)).isTrue();
            await().atMost(Duration.ofSeconds(5)).until(queue::idle);
            verify(repository, times(2)).finalizingUpper();
            clearInvocations(repository);
            await().during(Duration.ofMillis(500)).atMost(Duration.ofSeconds(2)).untilAsserted(() -> verifyNoInteractions(repository));
        } finally { release.countDown(); queue.stop(); }
    }

    @Test void workerRejectionReleasesUuidAndNextSignalCanDispatch() throws Exception {
        UploadSessionRepository repository = mock(UploadSessionRepository.class);
        UploadSessionLocks locks = new UploadSessionLocks();
        ScanKey key = key(UUID.randomUUID());
        when(repository.finalizingUpper()).thenReturn(Optional.of(key));
        when(repository.finalizingKeys(any(), any(), any(), any(), anyInt())).thenReturn(List.of(key));
        ScheduledExecutorService coordinator = Executors.newSingleThreadScheduledExecutor();
        ExecutorService workers = spy(Executors.newSingleThreadExecutor());
        doThrow(new RejectedExecutionException("P03.2 injected worker rejection")).when(workers).execute(any());
        CountDownLatch ran = new CountDownLatch(1);
        UploadFinalizationQueue queue = new UploadFinalizationQueue(repository, locks, 1, id -> ran.countDown(), coordinator, workers);
        try {
            queue.signal();
            await().atMost(Duration.ofSeconds(5)).until(queue::idle);
            assertThat(locks.acquire(key.getId())).isTrue();
            locks.release(key.getId());
            doCallRealMethod().when(workers).execute(any());
            queue.signal();
            assertThat(ran.await(5, TimeUnit.SECONDS)).isTrue();
        } finally { queue.stop(); }
    }

    @Test void rejectedSignalCanBeReconciledAndShutdownReleasesQueuedWork() throws Exception {
        UploadSessionRepository repository = mock(UploadSessionRepository.class);
        UploadSessionLocks locks = new UploadSessionLocks();
        ScanKey key = key(UUID.randomUUID());
        when(repository.finalizingUpper()).thenReturn(Optional.of(key));
        when(repository.finalizingKeys(any(), any(), any(), any(), anyInt())).thenReturn(List.of(key));
        ScheduledExecutorService coordinator = spy(Executors.newSingleThreadScheduledExecutor());
        doThrow(new RejectedExecutionException("P03.2 injected signal rejection")).when(coordinator).execute(any());
        ExecutorService workers = mock(ExecutorService.class);
        List<Runnable> queued = new CopyOnWriteArrayList<>();
        doAnswer(call -> { queued.add(call.getArgument(0)); return null; }).when(workers).execute(any());
        when(workers.shutdownNow()).thenReturn(queued);
        UploadFinalizationQueue queue = new UploadFinalizationQueue(repository, locks, 1, id -> fail("must stay queued"), coordinator, workers);
        try {
            assertThatCode(queue::signal).doesNotThrowAnyException();
            verifyNoInteractions(repository);
            doCallRealMethod().when(coordinator).execute(any());
            queue.signal();
            await().atMost(Duration.ofSeconds(5)).until(() -> queued.size() == 1);
            assertThat(locks.acquire(key.getId())).isFalse();
        } finally { queue.stop(); }
        assertThat(locks.acquire(key.getId())).isTrue();
        locks.release(key.getId());
    }

    @Test void shutdownInterruptsRunningWorkAndReleasesItsUuid() throws Exception {
        UploadSessionRepository repository = mock(UploadSessionRepository.class);
        UploadSessionLocks locks = new UploadSessionLocks();
        ScanKey key = key(UUID.randomUUID());
        when(repository.finalizingUpper()).thenReturn(Optional.of(key));
        when(repository.finalizingKeys(any(), any(), any(), any(), anyInt())).thenReturn(List.of(key));
        CountDownLatch entered = new CountDownLatch(1), interrupted = new CountDownLatch(1);
        UploadFinalizationQueue queue = new UploadFinalizationQueue(repository, locks, 1, id -> {
            entered.countDown();
            try { new CountDownLatch(1).await(); }
            catch (InterruptedException ex) { interrupted.countDown(); Thread.currentThread().interrupt(); }
        });
        queue.signal();
        try { assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue(); }
        finally { queue.stop(); }
        assertThat(interrupted.getCount()).isZero();
        assertThat(locks.acquire(key.getId())).isTrue();
        locks.release(key.getId());
    }
}
