package ru.tbcarus.photocloudserver.repository;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.transaction.annotation.Transactional;
import ru.tbcarus.photocloudserver.model.UploadSession;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface UploadSessionRepository extends JpaRepository<UploadSession, UUID> {
    Optional<UploadSession> findByIdAndUserId(UUID id, Long userId);
    Optional<UploadSession> findByUserIdAndClientRequestId(Long userId, UUID clientRequestId);
    List<UploadSession> findByUserIdAndPublicationPathIsNotNull(Long userId);

    @Modifying
    @Query("update UploadSession s set s.publicationPath = null where s.id = :id")
    void clearPublicationPath(UUID id);

    @Query("select coalesce(sum(s.size), 0) from UploadSession s where s.cleaned = false")
    long reservedBytes();

    // UUID сравнивает PostgreSQL: Java UUID.compareTo использует другой порядок знаковых половин.
    interface ScanKey {
        UUID getId();
        Instant getTime();
        Instant getRetryAt();
    }

    String PENDING = " from upload_sessions where cleaned = false";
    int MAX_FINALIZATION_ATTEMPTS = 4;
    String FINALIZING = " from upload_sessions where state = 'FINALIZING'"
            + " and finalization_attempts < " + MAX_FINALIZATION_ATTEMPTS;

    @Transactional
    @Modifying
    @Query("update UploadSession s set s.finalizationAttempts = 0, s.finalizationRetryAt = null"
            + " where s.state = 'FINALIZING' and s.finalizationAttempts >= " + MAX_FINALIZATION_ATTEMPTS)
    void resetExhaustedFinalizations();
    String EXPIRED = " from upload_sessions where cleaned = true"
            + " and state in ('COMPLETED', 'CANCELLED', 'FAILED', 'EXPIRED') and finished_at < :cutoff";
    // Без OR по nullable-курсору: нижняя граница остаётся Index Cond и в generic plan PostgreSQL.
    String AFTER = " > (coalesce(cast(:afterTime as timestamptz), '-infinity'::timestamptz),"
            + " coalesce(cast(:afterId as uuid), '00000000-0000-0000-0000-000000000000'::uuid))";
    String CREATED_WINDOW = " and (created_at, id)" + AFTER
            + " and (created_at, id) <= (:upperTime, :upperId) order by created_at, id limit :limit";

    @Query(value = "select id, created_at as time" + PENDING + " order by created_at desc, id desc limit 1", nativeQuery = true)
    Optional<ScanKey> maintenanceUpper();

    @Query(value = "select id, created_at as time" + PENDING + CREATED_WINDOW, nativeQuery = true)
    List<ScanKey> maintenanceKeys(Instant afterTime, UUID afterId, Instant upperTime, UUID upperId, int limit);

    @Query(value = "select id, created_at as time" + FINALIZING + " order by created_at desc, id desc limit 1", nativeQuery = true)
    Optional<ScanKey> finalizingUpper();

    @Query(value = "select id, created_at as time, finalization_retry_at as retryAt" + FINALIZING + CREATED_WINDOW, nativeQuery = true)
    List<ScanKey> finalizingKeys(Instant afterTime, UUID afterId, Instant upperTime, UUID upperId, int limit);

    @Query(value = "select id, finished_at as time" + EXPIRED + " order by finished_at desc, id desc limit 1", nativeQuery = true)
    Optional<ScanKey> expiredUpper(Instant cutoff);

    @Query(value = "select id, finished_at as time" + EXPIRED
            + " and (finished_at, id)" + AFTER
            + " and (finished_at, id) <= (:upperTime, :upperId) order by finished_at, id limit :limit", nativeQuery = true)
    List<ScanKey> expiredKeys(Instant cutoff, Instant afterTime, UUID afterId, Instant upperTime, UUID upperId, int limit);
}
