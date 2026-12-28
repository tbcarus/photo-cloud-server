package ru.tbcarus.photocloudserver.service.upload;

import lombok.extern.slf4j.Slf4j;
import ru.tbcarus.photocloudserver.repository.UploadSessionRepository;
import ru.tbcarus.photocloudserver.repository.UploadSessionRepository.ScanKey;

import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Consumer;

// В памяти только страница курсора и занятые места; очередь и повторы хранятся в БД.
@Slf4j
final class UploadFinalizationQueue {
    private static final int PAGE_SIZE = 100;
    private static final Duration DISPATCH_RETRY_DELAY = Duration.ofSeconds(5);
    private static final Duration SHUTDOWN_TIMEOUT = Duration.ofSeconds(10);
    private static final int MAX_DISPATCH_RETRIES = 3;
    private final UploadSessionRepository sessions;
    private final UploadSessionLocks locks;
    private final Consumer<UUID> finalizeLocked;
    private final int capacity;
    private final ScheduledExecutorService coordinator;
    private final ExecutorService workers;
    private final Set<UUID> active = new HashSet<>();
    private final Object gate = new Object();
    private boolean stopped, scheduled, wake, rescan, revisitOnCompletion;
    private int dispatchFailures;
    private int workerFailures;
    private ScheduledFuture<?> timer;
    private ScheduledFuture<?> infrastructureTimer;
    // Эти поля принадлежат только координатору.
    private ScanKey upper;
    private Instant afterTime;
    private UUID afterId;
    private final Deque<ScanKey> page = new ArrayDeque<>();
    private boolean lastPage;
    private Instant nextRetry;

    UploadFinalizationQueue(UploadSessionRepository sessions, UploadSessionLocks locks,
                            int capacity, Consumer<UUID> finalizeLocked) {
        this(sessions, locks, capacity, finalizeLocked,
                Executors.newSingleThreadScheduledExecutor(r -> daemon(r, "upload-dispatcher")),
                Executors.newFixedThreadPool(capacity, r -> daemon(r, "upload-finalizer")));
    }

    UploadFinalizationQueue(UploadSessionRepository sessions, UploadSessionLocks locks, int capacity,
                            Consumer<UUID> finalizeLocked, ScheduledExecutorService coordinator, ExecutorService workers) {
        this.sessions = sessions;
        this.locks = locks;
        this.capacity = capacity;
        this.finalizeLocked = finalizeLocked;
        this.coordinator = coordinator;
        this.workers = workers;
    }

    private static Thread daemon(Runnable runnable, String name) {
        Thread thread = new Thread(runnable, name);
        thread.setDaemon(true);
        return thread;
    }

    void signal() {
        synchronized (gate) {
            rescan = true;
            kick();
        }
    }

    // gate связывает последний просмотр с переходом в ожидание: сигнал не теряется на этой границе.
    private void kick() {
        if (stopped) return;
        wake = true;
        if (scheduled) return;
        scheduled = true;
        try { coordinator.execute(this::drain); }
        catch (RuntimeException ex) {
            scheduled = false;
            log.warn("Сигнал финализации сохранён до следующей сверки", ex);
        }
    }

    private void drain() {
        synchronized (gate) { wake = false; }
        try {
            dispatch();
            dispatchFailures = 0;
        } catch (Exception ex) {
            upper = null;
            page.clear();
            log.warn("Повторим подбор финализации", ex);
            synchronized (gate) {
                // Ошибка БД/executor не превращает освобождение места в непрерывный цикл.
                wake = false;
                rescan = true;
                if (++dispatchFailures <= MAX_DISPATCH_RETRIES) armInfrastructureRetry();
            }
        } finally {
            synchronized (gate) {
                scheduled = false;
                if (wake) kick();
            }
        }
    }

    private void dispatch() {
        while (true) {
            synchronized (gate) {
                if (stopped || active.size() >= capacity) return;
                if (upper == null) {
                    if (!rescan) return;
                    rescan = false;
                    afterTime = null;
                    afterId = null;
                    lastPage = false;
                    nextRetry = null;
                }
            }
            if (upper == null) {
                upper = sessions.finalizingUpper().orElse(null);
                if (upper == null) {
                    scheduleRetry();
                    synchronized (gate) { if (!rescan) return; }
                    continue;
                }
            }
            if (page.isEmpty() && !lastPage) {
                List<ScanKey> batch = sessions.finalizingKeys(afterTime, afterId, upper.getTime(), upper.getId(), PAGE_SIZE);
                page.addAll(batch);
                lastPage = batch.size() < PAGE_SIZE || (!batch.isEmpty()
                        && batch.get(batch.size() - 1).getId().equals(upper.getId()));
            }
            if (page.isEmpty()) {
                upper = null;
                scheduleRetry();
                continue;
            }
            ScanKey candidate = page.removeFirst();
            afterTime = candidate.getTime();
            afterId = candidate.getId();
            UUID id = candidate.getId();
            if (candidate.getRetryAt() != null && candidate.getRetryAt().isAfter(Instant.now())) {
                if (nextRetry == null || candidate.getRetryAt().isBefore(nextRetry)) nextRetry = candidate.getRetryAt();
                continue;
            }
            synchronized (gate) {
                if (stopped) return;
                if (active.contains(id)) {
                    revisitOnCompletion = true;
                    continue;
                }
                if (!locks.acquireOrNotify(id, this::signal)) continue;
                active.add(id);
                try { workers.execute(new Work(id)); }
                catch (RuntimeException ex) {
                    active.remove(id);
                    locks.release(id);
                    throw ex;
                }
            }
        }
    }

    private final class Work implements Runnable {
        private final UUID id;
        Work(UUID id) { this.id = id; }
        @Override public void run() {
            try { finalizeLocked.accept(id); }
            catch (Exception ex) {
                log.warn("Не удалось сохранить повтор финализации {}", id, ex);
                synchronized (gate) {
                    if (++workerFailures <= MAX_DISPATCH_RETRIES) armInfrastructureRetry();
                }
            } finally { release(); }
        }
        void release() {
            locks.release(id);
            synchronized (gate) {
                active.remove(id);
                if (revisitOnCompletion) {
                    rescan = true;
                    revisitOnCompletion = false;
                }
                kick();
            }
        }
    }

    private void scheduleRetry() {
        synchronized (gate) {
            if (timer != null) timer.cancel(false);
            timer = null;
            if (nextRetry != null) arm(Duration.between(Instant.now(), nextRetry));
        }
    }

    private void arm(Duration delay) {
        if (stopped) return;
        if (timer != null) timer.cancel(false);
        timer = coordinator.schedule(this::signal, Math.max(1, delay.toMillis()), TimeUnit.MILLISECONDS);
    }

    private void armInfrastructureRetry() {
        if (stopped) return;
        if (infrastructureTimer != null && !infrastructureTimer.isDone()) return;
        infrastructureTimer = coordinator.schedule(this::signal, DISPATCH_RETRY_DELAY.toMillis(), TimeUnit.MILLISECONDS);
    }

    void stop() {
        synchronized (gate) { stopped = true; }
        coordinator.shutdownNow();
        // Задач в очереди workers не больше capacity; снятые до запуска тоже освобождают UUID.
        workers.shutdownNow().forEach(task -> ((Work) task).release());
        try { workers.awaitTermination(SHUTDOWN_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS); }
        catch (InterruptedException ex) { Thread.currentThread().interrupt(); }
    }

    boolean idle() {
        synchronized (gate) { return !scheduled && active.isEmpty(); }
    }
}
