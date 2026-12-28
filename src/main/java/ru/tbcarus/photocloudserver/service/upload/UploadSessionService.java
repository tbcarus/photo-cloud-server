package ru.tbcarus.photocloudserver.service.upload;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import ru.tbcarus.photocloudserver.exception.*;
import ru.tbcarus.photocloudserver.model.UploadSession;
import ru.tbcarus.photocloudserver.model.UploadSession.State;
import ru.tbcarus.photocloudserver.model.User;
import ru.tbcarus.photocloudserver.model.dto.*;
import ru.tbcarus.photocloudserver.repository.UploadSessionRepository;
import ru.tbcarus.photocloudserver.repository.UploadSessionRepository.ScanKey;
import ru.tbcarus.photocloudserver.repository.UserRepository;
import ru.tbcarus.photocloudserver.service.FileItemService;
import ru.tbcarus.photocloudserver.service.FolderService;
import ru.tbcarus.photocloudserver.service.metadata.VideoCaptureTime;
import ru.tbcarus.photocloudserver.service.storage.StorageProperties;
import ru.tbcarus.photocloudserver.util.FileUtils;

import java.io.*;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Path;
import java.time.Instant;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;

@Service
@RequiredArgsConstructor
@Slf4j
public class UploadSessionService {
    private final UploadSessionRepository sessions;
    private final UserRepository users;
    private final UploadProperties properties;
    private final StorageProperties storageProperties;
    private final UploadStorage storage;
    private final UploadSessionLocks locks;
    private final FileItemService files;
    private final FolderService folders;
    private final PlatformTransactionManager transactionManager;
    private final ObjectMapper mapper;
    private Semaphore receivers;
    private UploadFinalizationQueue finalizations;
    private static final List<Duration> FINALIZATION_RETRY_DELAYS = List.of(
            Duration.ofSeconds(1), Duration.ofSeconds(5), Duration.ofSeconds(30));

    @PostConstruct
    void initialize() {
        receivers = new Semaphore(properties.getMaxConcurrentChunks());
        finalizations = new UploadFinalizationQueue(sessions, locks, properties.getMaxConcurrentFinalizations(), this::finalizeLocked);
    }

    @EventListener(ApplicationReadyEvent.class)
    public void startFinalization() {
        sessions.resetExhaustedFinalizations();
        submitFinalization();
    }

    @PreDestroy
    void stop() { if (finalizations != null) finalizations.stop(); }

    // Короткая сериализация создания гарантирует общий лимит резервирования и идемпотентность в одном Server.
    public synchronized UploadSessionDto create(CreateUploadSessionRequest request, User user) {
        Instant capturedAt = VideoCaptureTime.parse(request.capturedAt());
        Optional<UploadSession> previous = sessions.findByUserIdAndClientRequestId(user.getId(), request.clientRequestId());
        if (previous.isPresent()) {
            UploadSession session = previous.get();
            if (!Objects.equals(session.getFolderId(), request.folderId())
                    || !Objects.equals(session.getOriginalFilename(), request.originalFilename())
                    || session.getSize() != request.size()
                    || !session.getChecksum().equalsIgnoreCase(request.checksum())
                    || !Objects.equals(session.getBackupSource(), request.backupSource())
                    || !Objects.equals(session.getCapturedAt(), capturedAt)) {
                throw conflict("REQUEST_MISMATCH");
            }
            return dto(session);
        }
        if (request.size() <= storageProperties.getMaxFileSizeBytes()) {
            throw new IllegalArgumentException("Use multipart for files within storage.max-file-size-bytes");
        }
        if (request.size() > properties.getMaxFileSizeBytes()) {
            throw new FileSizeLimitExceededException(properties.getMaxFileSizeBytes());
        }
        files.validateUploadTarget(user, request.folderId(), request.originalFilename(), request.backupSource());
        if (request.size() > properties.getMaxReservedBytes() - sessions.reservedBytes()) {
            throw new UploadSessionException(HttpStatus.TOO_MANY_REQUESTS, "UPLOAD_CAPACITY_EXCEEDED");
        }
        UploadSession session = new UploadSession();
        session.setId(UUID.randomUUID());
        session.setUserId(user.getId());
        session.setClientRequestId(request.clientRequestId());
        session.setFolderId(request.folderId());
        session.setOriginalFilename(request.originalFilename());
        session.setSize(request.size());
        session.setChecksum(request.checksum().toLowerCase(Locale.ROOT));
        session.setBackupSource(request.backupSource());
        session.setCapturedAt(capturedAt);
        session.setState(State.UPLOADING);
        session.setCreatedAt(now());
        session.setLastActivityAt(session.getCreatedAt());
        return dto(sessions.saveAndFlush(session));
    }

    public UploadSessionDto get(UUID id, User user) { return dto(owned(id, user)); }

    public UploadSessionDto patch(UUID id, User user, long offset, long contentLength, InputStream input) throws IOException {
        owned(id, user);
        acquire(id);
        boolean receiving = false;
        try {
            UploadSession session = owned(id, user);
            requireUploading(session);
            if (offset != session.getConfirmedOffset()) throw conflict("OFFSET_MISMATCH");
            long maximum = Math.min(properties.getMaxChunkSizeBytes(), session.getSize() - offset);
            if (maximum == 0) throw conflict("UPLOAD_ALREADY_FULL");
            if (contentLength > maximum) throw new FileSizeLimitExceededException(maximum);
            if (contentLength == 0) throw new IllegalArgumentException("Empty chunk");
            receiving = receivers.tryAcquire();
            if (!receiving) throw new UploadSessionException(HttpStatus.SERVICE_UNAVAILABLE, "UPLOAD_BUSY");
            if (!reconcile(session)) throw conflict("STORAGE_INCONSISTENT");
            long length = storage.receive(id, input, contentLength, maximum);
            storage.append(session);
            session.setConfirmedOffset(offset + length);
            session.setLastActivityAt(now());
            // force(true) завершён до фиксации offset. Неизвестный исход COMMIT выясняется следующим GET.
            return dto(sessions.saveAndFlush(session));
        } finally {
            if (receiving) {
                try { storage.discardChunk(id); }
                catch (IOException ex) { log.warn("Повторим удаление блока {}", id, ex); }
                receivers.release();
            }
            locks.release(id);
        }
    }

    public UploadSessionDto complete(UUID id, User user) {
        UploadSession current = owned(id, user);
        if (current.getState() != State.UPLOADING) return dto(current);
        acquire(id);
        boolean[] completionRegistered = {false};
        try {
            UploadSession writable = owned(id, user);
            if (writable.getState() != State.UPLOADING) return dto(writable);
            // Сохраняем прежний терминальный исход истечения TTL перед ответом 409.
            requireUploading(writable);
            if (writable.getConfirmedOffset() != writable.getSize()) throw conflict("UPLOAD_INCOMPLETE");
            // REQUIRED: при внешней транзакции UUID остаётся занят до её фактического завершения.
            return new TransactionTemplate(transactionManager).execute(status -> {
                TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                    @Override public void afterCompletion(int outcome) {
                        locks.release(id);
                        if (outcome == STATUS_COMMITTED) submitFinalization();
                    }
                });
                completionRegistered[0] = true;
                UploadSession session = owned(id, user);
                if (session.getState() != State.UPLOADING) return dto(session);
                session.setState(State.FINALIZING);
                session.setLastActivityAt(now());
                return dto(sessions.saveAndFlush(session));
            });
        } finally {
            if (!completionRegistered[0]) locks.release(id);
        }
    }

    public UploadSessionDto cancel(UUID id, User user) {
        UploadSession current = owned(id, user);
        if (current.getState() == State.COMPLETED) throw conflict("UPLOAD_COMPLETED");
        acquire(id);
        try {
            UploadSession session = owned(id, user);
            if (session.getState() == State.COMPLETED) throw conflict("UPLOAD_COMPLETED");
            if (!session.terminal()) finish(session, State.CANCELLED, null);
            cleanup(session);
            return dto(sessions.findById(id).orElseThrow());
        } finally { locks.release(id); }
    }

    @Scheduled(fixedDelayString = "${upload.maintenance-interval}", initialDelayString = "${upload.maintenance-interval}")
    public void maintain() {
        Instant checkedAt = now();
        Instant resultCutoff = checkedAt.minus(properties.getResultTtl());
        scan(sessions.maintenanceUpper(), sessions::maintenanceKeys, id -> maintainSession(id, checkedAt));
        scan(sessions.expiredUpper(resultCutoff),
                (afterTime, afterId, upperTime, upperId, limit) ->
                        sessions.expiredKeys(resultCutoff, afterTime, afterId, upperTime, upperId, limit),
                id -> deleteExpiredResult(id, resultCutoff));
        sessions.resetExhaustedFinalizations();
        submitFinalization();
    }

    @FunctionalInterface
    private interface KeyPage {
        List<ScanKey> load(Instant afterTime, UUID afterId, Instant upperTime, UUID upperId, int limit);
    }

    private void scan(Optional<ScanKey> boundary, KeyPage query, java.util.function.Consumer<UUID> action) {
        if (boundary.isEmpty()) return;
        ScanKey upper = boundary.get();
        Instant afterTime = null;
        UUID afterId = null;
        while (!Thread.currentThread().isInterrupted()) {
            List<ScanKey> batch = query.load(afterTime, afterId, upper.getTime(), upper.getId(), 100);
            if (batch.isEmpty()) return;
            for (ScanKey key : batch) {
                if (Thread.currentThread().isInterrupted()) return;
                // Продвигаемся по отобранным ключам независимо от блокировки и исхода обработки.
                afterTime = key.getTime();
                afterId = key.getId();
                try { action.accept(key.getId()); }
                catch (Exception ex) { log.warn("Повторим обработку сессии {}", key.getId(), ex); }
            }
            if (batch.size() < 100 || (afterTime.equals(upper.getTime()) && afterId.equals(upper.getId()))) return;
        }
    }

    private void deleteExpiredResult(UUID id, Instant cutoff) {
        if (!locks.acquire(id)) return;
        try {
            UploadSession current = sessions.findById(id).orElse(null);
            if (current != null && current.terminal() && current.isCleaned()
                    && current.getFinishedAt().isBefore(cutoff)) sessions.deleteById(id);
        } finally { locks.release(id); }
    }

    private void maintainSession(UUID id, Instant checkedAt) {
        if (!locks.acquire(id)) return;
        try {
            UploadSession session = sessions.findById(id).orElse(null);
            if (session == null || session.isCleaned()) return;
            if (!session.terminal() && session.getLastActivityAt().plus(properties.getInactivityTtl()).isBefore(checkedAt)) {
                finish(session, State.EXPIRED, "UPLOAD_EXPIRED");
            }
            if (session.terminal()) {
                cleanup(session);
            } else if (session.getState() == State.UPLOADING) {
                reconcile(session);
                storage.discardChunk(id);
            }
        } catch (Exception ex) {
            log.warn("Повторим обслуживание сессии {}", id, ex);
        } finally { locks.release(id); }
    }

    void submitFinalization() {
        try { finalizations.signal(); }
        catch (RuntimeException ex) { log.warn("Финализацию подхватит штатная сверка", ex); }
    }

    // Устойчивая очередь — FINALIZING в БД. После перезапуска хеширование и регистрация повторяются.
    public void finalizeSession(UUID id) {
        if (!locks.acquire(id)) return;
        try { finalizeLocked(id); }
        finally { locks.release(id); }
    }

    private void finalizeLocked(UUID id) {
        try {
            UploadSession session = sessions.findById(id).orElseThrow();
            if (session.getState() != State.FINALIZING || Thread.currentThread().isInterrupted()) return;
            if (session.getFinalizationAttempts() >= UploadSessionRepository.MAX_FINALIZATION_ATTEMPTS
                    || (session.getFinalizationRetryAt() != null && session.getFinalizationRetryAt().isAfter(now()))) return;
            session.setFinalizationAttempts(session.getFinalizationAttempts() + 1);
            session.setFinalizationRetryAt(null);
            sessions.saveAndFlush(session);
            User user = users.findById(session.getUserId()).orElseThrow();
            // Сначала убираем публикацию прерванной попытки, затем проверяем файл сборки.
            new TransactionTemplate(transactionManager).executeWithoutResult(status -> folders.lockUserTree(user));
            session = sessions.findById(id).orElseThrow();
            if (!reconcile(session)) return;
            FileUtils.StreamedFileInfo actual = storage.hash(id, properties.getMaxFileSizeBytes());
            if (actual.size() != session.getSize() || !actual.checksum().equals(session.getChecksum())) {
                finish(session, State.FAILED, "CHECKSUM_MISMATCH");
                cleanup(session);
                return;
            }
            UploadSession ready = session;
            files.registerResumable(ready, user, storage.data(id), (destination, result) -> publish(ready, destination, result));
            cleanup(sessions.findById(id).orElseThrow());
        } catch (FolderNotFoundException | ManagedFolderException | FileConflictException | IllegalArgumentException ex) {
            failIfUnfinished(id, "DESTINATION_UNAVAILABLE");
        } catch (Exception ex) {
            // Включая неизвестный исход COMMIT: не перезаписываем возможный COMPLETED терминальной ошибкой.
            log.warn("Повторим финализацию сессии {}", id, ex);
            deferFinalization(id);
        }
    }

    private void deferFinalization(UUID id) {
        UploadSession current = sessions.findById(id).orElseThrow();
        if (current.getState() != State.FINALIZING || Thread.currentThread().isInterrupted()) return;
        int attempt = current.getFinalizationAttempts();
        if (attempt > 0 && attempt <= FINALIZATION_RETRY_DELAYS.size()) {
            current.setFinalizationRetryAt(now().plus(FINALIZATION_RETRY_DELAYS.get(attempt - 1)));
            sessions.saveAndFlush(current);
            submitFinalization();
        }
    }

    private void publish(UploadSession session, Path destination, FileItemDto result) {
        try {
            if (destination != null) {
                TransactionTemplate journal = new TransactionTemplate(transactionManager);
                journal.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
                journal.executeWithoutResult(status -> {
                    UploadSession current = sessions.findById(session.getId()).orElseThrow();
                    current.setPublicationPath(destination.toString());
                    sessions.saveAndFlush(current);
                });
                session.setPublicationPath(destination.toString());
                storage.publish(session.getId(), destination);
            }
            session.setResultJson(mapper.writeValueAsString(result));
            session.setState(State.COMPLETED);
            session.setFinishedAt(now());
            session.setLastActivityAt(session.getFinishedAt());
            sessions.saveAndFlush(session);
        } catch (FileAlreadyExistsException ex) {
            throw new FileConflictException("Physical name is already occupied");
        } catch (IOException ex) {
            throw new UncheckedIOException(ex);
        }
    }

    private void failIfUnfinished(UUID id, String reason) {
        UploadSession current = sessions.findById(id).orElseThrow();
        if (!current.terminal()) finish(current, State.FAILED, reason);
        cleanup(current);
    }

    private boolean reconcile(UploadSession session) throws IOException {
        if (storage.reconcile(session)) return true;
        finish(session, State.FAILED, "STORAGE_INCONSISTENT");
        return false;
    }

    private void cleanup(UploadSession session) {
        if (!session.terminal() || session.isCleaned()) return;
        try {
            User user = users.findById(session.getUserId()).orElseThrow();
            new TransactionTemplate(transactionManager).executeWithoutResult(status -> folders.lockUserTree(user));
            UploadSession latest = sessions.findById(session.getId()).orElseThrow();
            storage.clean(latest.getId());
            latest.setCleaned(true);
            sessions.saveAndFlush(latest);
        } catch (Exception ex) {
            log.warn("Повторим очистку сессии {}", session.getId(), ex);
        }
    }

    private void finish(UploadSession session, State state, String error) {
        session.setState(state);
        session.setError(error);
        session.setFinishedAt(now());
        sessions.saveAndFlush(session);
    }

    private UploadSession owned(UUID id, User user) {
        return sessions.findByIdAndUserId(id, user.getId())
                .orElseThrow(() -> new UploadSessionException(HttpStatus.NOT_FOUND, "UPLOAD_SESSION_NOT_FOUND"));
    }

    private void requireUploading(UploadSession session) {
        if (!session.terminal() && session.getLastActivityAt().plus(properties.getInactivityTtl()).isBefore(Instant.now())) {
            finish(session, State.EXPIRED, "UPLOAD_EXPIRED");
        }
        if (session.getState() != State.UPLOADING) throw conflict("UPLOAD_NOT_WRITABLE");
    }

    private void acquire(UUID id) { if (!locks.acquire(id)) throw conflict("UPLOAD_BUSY"); }
    private Instant now() { return Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MICROS); }
    private UploadSessionException conflict(String reason) { return new UploadSessionException(HttpStatus.CONFLICT, reason); }

    private UploadSessionDto dto(UploadSession session) {
        try {
            FileItemDto result = session.getResultJson() == null ? null : mapper.readValue(session.getResultJson(), FileItemDto.class);
            return new UploadSessionDto(session.getId(), session.getClientRequestId(), session.getFolderId(),
                    session.getOriginalFilename(), session.getSize(), session.getChecksum(), session.getBackupSource(), session.getCapturedAt(),
                    session.getConfirmedOffset(), session.getState(), session.getCreatedAt(), session.getLastActivityAt(),
                    session.getFinishedAt(), properties.getMaxChunkSizeBytes(), result, session.getError());
        } catch (JsonProcessingException ex) { throw new IllegalStateException("Invalid upload result", ex); }
    }
}
