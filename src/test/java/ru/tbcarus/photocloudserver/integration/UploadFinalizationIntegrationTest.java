package ru.tbcarus.photocloudserver.integration;

import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import ru.tbcarus.photocloudserver.model.*;
import ru.tbcarus.photocloudserver.model.dto.*;
import ru.tbcarus.photocloudserver.repository.UploadSessionRepository;
import ru.tbcarus.photocloudserver.service.FolderService;
import ru.tbcarus.photocloudserver.service.upload.*;

import java.io.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

import static org.assertj.core.api.Assertions.*;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@TestPropertySource(properties = {"upload.max-concurrent-finalizations=2", "upload.maintenance-interval=PT24H"})
class UploadFinalizationIntegrationTest extends AbstractIntegrationTest {
    @MockitoSpyBean UploadSessionService service;
    @MockitoSpyBean UploadStorage storage;
    @MockitoSpyBean UploadSessionRepository sessions;
    @Autowired FolderService folders;
    @Autowired UploadProperties properties;
    @Autowired UploadSessionLocks locks;
    @Autowired PlatformTransactionManager transactions;
    private static final byte[] BYTES = new byte[2048];
    static { new Random(32).nextBytes(BYTES); }

    @BeforeEach void settleStartup() { FinalizationTestSupport.awaitIdle(service); }
    @AfterEach void settleWorkers() { FinalizationTestSupport.awaitIdle(service); }

    private User owner() { return createUser("events@test.local", "pass1"); }
    private UploadSessionDto ready(User owner, String name) throws IOException {
        var session = service.create(new CreateUploadSessionRequest(UUID.randomUUID(), folders.getOrCreateRoot(owner).getId(),
                name, BYTES.length, sha256(BYTES), null), owner);
        service.patch(session.id(), owner, 0, BYTES.length, new ByteArrayInputStream(BYTES));
        return session;
    }
    private void completed(UUID id) {
        await().atMost(Duration.ofSeconds(20)).untilAsserted(() ->
                assertThat(sessions.findById(id).orElseThrow().getState()).isEqualTo(UploadSession.State.COMPLETED));
    }

    private ru.tbcarus.photocloudserver.util.FileUtils.StreamedFileInfo hashInsideLoop(
            UUID id, long maximum, Runnable entered, CountDownLatch release) throws IOException {
        try (InputStream input = new FilterInputStream(java.nio.file.Files.newInputStream(storage.data(id))) {
            int reads;
            @Override public int read(byte[] bytes, int offset, int length) throws IOException {
                if (++reads == 2) {
                    // Первые 512 байт уже переданы SHA-256; обе нити стоят внутри его цикла чтения.
                    entered.run();
                    try { assertThat(release.await(15, TimeUnit.SECONDS)).isTrue(); }
                    catch (InterruptedException ex) { Thread.currentThread().interrupt(); throw new InterruptedIOException(); }
                }
                return super.read(bytes, offset, Math.min(512, length));
            }
        }) {
            return ru.tbcarus.photocloudserver.util.FileUtils.writeAndCalculateSHA256(input, OutputStream.nullOutputStream(), maximum);
        }
    }

    @Test void completeReturnsWhileHashIsBlockedAndGetDownloadsExactBytes() throws Exception {
        User owner = owner();
        var upload = ready(owner, "event.bin");
        String token = loginAndGetAccessToken(owner.getEmail(), "pass1");
        CountDownLatch hashing = new CountDownLatch(1), release = new CountDownLatch(1);
        doAnswer(call -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            hashing.countDown();
            assertThat(release.await(15, TimeUnit.SECONDS)).isTrue();
            return call.callRealMethod();
        }).when(storage).hash(eq(upload.id()), anyLong());
        clearInvocations(service);
        try {
            mockMvc.perform(post("/api/v1/upload-sessions/" + upload.id() + "/complete").header("Authorization", authHeader(token)))
                    .andExpect(status().isAccepted()).andExpect(jsonPath("$.state").value("FINALIZING"));
            // До этого барьера не было ни GET, ни ручной/периодической сверки.
            assertThat(hashing.await(10, TimeUnit.SECONDS)).isTrue();
            verify(service, never()).maintain();
            assertThat(release.getCount()).isEqualTo(1);
            assertThat(service.complete(upload.id(), owner).state()).isEqualTo(UploadSession.State.FINALIZING);
            assertThatThrownBy(() -> service.cancel(upload.id(), owner)).hasMessage("UPLOAD_BUSY");
        } finally { release.countDown(); }
        completed(upload.id());
        FinalizationTestSupport.awaitIdle(service);
        var result = service.get(upload.id(), owner).result();
        mockMvc.perform(get("/api/v1/upload-sessions/" + upload.id()).header("Authorization", authHeader(token)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.result.id").value(result.getId()));
        mockMvc.perform(get("/api/v1/files/" + result.getId() + "/download").header("Authorization", authHeader(token)))
                .andExpect(status().isOk()).andExpect(content().bytes(BYTES));
        verify(storage, times(1)).hash(eq(upload.id()), anyLong());
    }

    @Test void outerCommitOwnsSignalAndRollbackNeverHashes() throws Exception {
        User owner = owner();
        var upload = ready(owner, "transaction.bin");
        new TransactionTemplate(transactions).executeWithoutResult(status -> {
            assertThat(service.complete(upload.id(), owner).state()).isEqualTo(UploadSession.State.FINALIZING);
            assertThat(locks.acquire(upload.id())).isFalse();
            assertThatCode(() -> verify(storage, never()).hash(any(), anyLong())).doesNotThrowAnyException();
            status.setRollbackOnly();
        });
        FinalizationTestSupport.awaitIdle(service);
        assertThat(service.get(upload.id(), owner).state()).isEqualTo(UploadSession.State.UPLOADING);
            assertThatCode(() -> verify(storage, never()).hash(any(), anyLong())).doesNotThrowAnyException();
        assertThat(locks.acquire(upload.id())).isTrue();
        locks.release(upload.id());
        new TransactionTemplate(transactions).executeWithoutResult(status -> {
            service.complete(upload.id(), owner);
            assertThat(locks.acquire(upload.id())).isFalse();
            assertThatCode(() -> verify(storage, never()).hash(any(), anyLong())).doesNotThrowAnyException();
        });
        completed(upload.id());
    }

    @Test void configuredPeakAndQueuedCancellationAndNextWorkOnSlotRelease() throws Exception {
        User owner = owner();
        int capacity = properties.getMaxConcurrentFinalizations();
        List<UploadSessionDto> uploads = new ArrayList<>();
        for (int i = 0; i < capacity + 2; i++) uploads.add(ready(owner, "pool-" + i + ".bin"));
        AtomicInteger active = new AtomicInteger(), peak = new AtomicInteger();
        Set<UUID> hashingIds = ConcurrentHashMap.newKeySet();
        CountDownLatch entered = new CountDownLatch(capacity), release = new CountDownLatch(1);
        doAnswer(call -> {
            UUID id = call.getArgument(0);
            try {
                return hashInsideLoop(id, call.getArgument(1), () -> {
                    assertThat(hashingIds.add(id)).isTrue();
                    peak.accumulateAndGet(active.incrementAndGet(), Math::max);
                    entered.countDown();
                }, release);
            } finally { active.decrementAndGet(); hashingIds.remove(id); }
        }).when(storage).hash(any(), anyLong());
        try {
            for (int i = 0; i < capacity; i++) service.complete(uploads.get(i).id(), owner);
            assertThat(entered.await(10, TimeUnit.SECONDS)).isTrue();
            assertThat(active.get()).isEqualTo(capacity);
            service.complete(uploads.get(capacity).id(), owner);
            service.complete(uploads.get(capacity + 1).id(), owner);
            assertThat(service.cancel(uploads.get(capacity).id(), owner).state()).isEqualTo(UploadSession.State.CANCELLED);
        } finally { release.countDown(); }
        completed(uploads.get(capacity + 1).id());
        FinalizationTestSupport.awaitIdle(service);
        assertThat(peak.get()).isEqualTo(capacity);
        assertThat(fileItemRepository.count()).isEqualTo(capacity + 1);
        verify(storage, never()).hash(eq(uploads.get(capacity).id()), anyLong());
        System.out.printf("P03.2 measured hash peak: configured=%d, actual=%d%n", capacity, peak.get());
    }

    @Test void saveFailureRollsBackCompleteAndUnlocksUuid() throws Exception {
        User owner = owner();
        var upload = ready(owner, "rollback.bin");
        doAnswer(call -> {
            mockingDetails(sessions).getMockCreationSettings().getDefaultAnswer().answer(call);
            throw new IllegalStateException("P03.2 rollback after flush");
        }).when(sessions).saveAndFlush(any());
        assertThatThrownBy(() -> service.complete(upload.id(), owner)).hasMessage("P03.2 rollback after flush");
        reset(sessions);
        assertThat(service.get(upload.id(), owner).state()).isEqualTo(UploadSession.State.UPLOADING);
        verify(storage, never()).hash(any(), anyLong());
        assertThat(locks.acquire(upload.id())).isTrue();
        locks.release(upload.id());
        service.complete(upload.id(), owner);
        completed(upload.id());
    }

    @Test void olderUploadCompletedBehindCursorIsNotLost() throws Exception {
        User owner = owner();
        var older = ready(owner, "older.bin");
        int capacity = properties.getMaxConcurrentFinalizations();
        List<UploadSessionDto> later = new ArrayList<>();
        for (int i = 0; i < capacity; i++) later.add(ready(owner, "later-" + i + ".bin"));
        CountDownLatch entered = new CountDownLatch(capacity), release = new CountDownLatch(1);
        doAnswer(call -> {
            entered.countDown();
            assertThat(release.await(15, TimeUnit.SECONDS)).isTrue();
            return call.callRealMethod();
        }).when(storage).hash(any(), anyLong());
        try {
            for (var item : later) service.complete(item.id(), owner);
            assertThat(entered.await(10, TimeUnit.SECONDS)).isTrue();
            service.complete(older.id(), owner);
        } finally { release.countDown(); }
        completed(older.id());
        FinalizationTestSupport.awaitIdle(service);
        assertThat(fileItemRepository.count()).isEqualTo(capacity + 1);
    }

    @Test void concurrentCompleteSameUuidAndOwnerDuplicatesPublishOnce() throws Exception {
        User owner = owner();
        var first = ready(owner, "duplicate.bin");
        var second = ready(owner, "duplicate.bin");
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch hashing = new CountDownLatch(properties.getMaxConcurrentFinalizations()), release = new CountDownLatch(1);
        doAnswer(call -> {
            hashing.countDown();
            assertThat(release.await(15, TimeUnit.SECONDS)).isTrue();
            return call.callRealMethod();
        }).when(storage).hash(any(), anyLong());
        ExecutorService clients = Executors.newFixedThreadPool(4);
        try {
            List<Future<?>> calls = new ArrayList<>();
            for (int i = 0; i < 4; i++) calls.add(clients.submit(() -> {
                try { start.await(); service.complete(first.id(), owner); }
                catch (ru.tbcarus.photocloudserver.exception.UploadSessionException ex) { assertThat(ex.getMessage()).isEqualTo("UPLOAD_BUSY"); }
                catch (InterruptedException ex) { throw new AssertionError(ex); }
            }));
            start.countDown();
            for (Future<?> call : calls) call.get(10, TimeUnit.SECONDS);
            service.complete(second.id(), owner);
            assertThat(hashing.await(10, TimeUnit.SECONDS)).isTrue();
            release.countDown();
            completed(first.id()); completed(second.id());
            FinalizationTestSupport.awaitIdle(service);
            assertThat(service.get(first.id(), owner).result().getId()).isEqualTo(service.get(second.id(), owner).result().getId());
            assertThat(fileItemRepository.count()).isEqualTo(1);
            verify(storage, times(1)).hash(eq(first.id()), anyLong());
            verify(storage, times(1)).hash(eq(second.id()), anyLong());
        } finally { release.countDown(); clients.shutdownNow(); }
    }

    @Test void busyEarlierUuidIsRevisitedOnUnlockWithoutAnotherClientSignal() throws Exception {
        User owner = owner();
        var blocked = ready(owner, "blocked.bin");
        var later = ready(owner, "later.bin");
        FinalizationTestSupport.suppressSignals(service);
        service.complete(blocked.id(), owner);
        assertThat(locks.acquire(blocked.id())).isTrue();
        FinalizationTestSupport.restoreSignals(service);
        try {
            service.complete(later.id(), owner);
            completed(later.id());
            assertThat(service.get(blocked.id(), owner).state()).isEqualTo(UploadSession.State.FINALIZING);
        } finally { locks.release(blocked.id()); }
        completed(blocked.id());
    }

    @Test void lostSignalIsRecoveredByOneMaintenancePassWithoutRestart() throws Exception {
        User owner = owner();
        var upload = ready(owner, "lost.bin");
        FinalizationTestSupport.suppressSignals(service);
        service.complete(upload.id(), owner);
        FinalizationTestSupport.awaitIdle(service);
        assertThat(service.get(upload.id(), owner).state()).isEqualTo(UploadSession.State.FINALIZING);
            assertThatCode(() -> verify(storage, never()).hash(any(), anyLong())).doesNotThrowAnyException();
        FinalizationTestSupport.restoreSignals(service);
        service.maintain();
        completed(upload.id());
    }

    @Test void transientErrorRetriesAfterDelayAndDoesNotHoldOtherUuids() throws Exception {
        User owner = owner();
        var broken = ready(owner, "retry.bin");
        var healthy = ready(owner, "healthy.bin");
        List<Instant> attempts = new CopyOnWriteArrayList<>();
        doAnswer(call -> {
            attempts.add(Instant.now());
            if (attempts.size() == 1) throw new IOException("P03.2 transient hash error");
            return call.callRealMethod();
        }).when(storage).hash(eq(broken.id()), anyLong());
        service.complete(broken.id(), owner);
        await().atMost(Duration.ofSeconds(10)).until(() -> sessions.findById(broken.id()).orElseThrow().getFinalizationRetryAt() != null);
        service.complete(healthy.id(), owner);
        completed(healthy.id());
        completed(broken.id());
        assertThat(attempts).hasSize(2);
        assertThat(Duration.between(attempts.get(0), attempts.get(1))).isGreaterThanOrEqualTo(Duration.ofSeconds(1));
    }

    @Test void exhaustedRetriesWaitForReconciliation() throws Exception {
        User owner = owner();
        var broken = ready(owner, "exhausted.bin");
        doThrow(new IOException("P03.2 persistent hash error")).when(storage).hash(eq(broken.id()), anyLong());
        service.complete(broken.id(), owner);
        // Сдвигаем только сохранённый срок: не ждём производственные 5 и 30 секунд.
        for (int attempt = 1; attempt <= 4; attempt++) {
            int expected = attempt;
            await().atMost(Duration.ofSeconds(10)).until(() -> {
                var row = sessions.findById(broken.id()).orElseThrow();
                return row.getFinalizationAttempts() == expected && (expected == 4 || row.getFinalizationRetryAt() != null);
            });
            FinalizationTestSupport.awaitIdle(service);
            if (attempt < 4) {
                jdbcTemplate.update("update upload_sessions set finalization_retry_at=? where id=?",
                        java.sql.Timestamp.from(Instant.now().minusSeconds(1)), broken.id());
                FinalizationTestSupport.signal(service);
            }
        }
        FinalizationTestSupport.signal(service);
        FinalizationTestSupport.awaitIdle(service);
        verify(storage, times(4)).hash(eq(broken.id()), anyLong());
        assertThat(service.get(broken.id(), owner).state()).isEqualTo(UploadSession.State.FINALIZING);
        reset(storage);
        service.maintain();
        completed(broken.id());
    }
}
