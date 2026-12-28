package ru.tbcarus.photocloudserver.integration;

import org.hibernate.resource.jdbc.spi.StatementInspector;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import ru.tbcarus.photocloudserver.model.UploadSession;
import ru.tbcarus.photocloudserver.model.User;
import ru.tbcarus.photocloudserver.repository.UploadSessionRepository;
import ru.tbcarus.photocloudserver.repository.UploadSessionRepository.ScanKey;
import ru.tbcarus.photocloudserver.service.FolderService;
import ru.tbcarus.photocloudserver.service.upload.*;

import java.io.IOException;
import java.nio.file.Files;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@TestPropertySource(properties = "spring.jpa.properties.hibernate.session_factory.statement_inspector=ru.tbcarus.photocloudserver.integration.UploadSessionScanIntegrationTest$SqlCounter")
class UploadSessionScanIntegrationTest extends AbstractIntegrationTest {
    @Autowired UploadSessionService service;
    @Autowired UploadProperties properties;
    @Autowired FolderService folders;
    @MockitoSpyBean UploadSessionRepository sessions;
    @Autowired UploadSessionLocks locks;
    @MockitoSpyBean UploadStorage storage;
    private static final Instant CREATED = Instant.parse("2026-01-01T00:00:00Z");

    public static class SqlCounter implements StatementInspector {
        static final Queue<String> SQL = new ConcurrentLinkedQueue<>();
        @Override public String inspect(String sql) {
            if (sql.toLowerCase(Locale.ROOT).contains("upload_sessions")) SQL.add(sql);
            return sql;
        }
    }

    private void awaitFinalizer() throws Exception {
        FinalizationTestSupport.awaitIdle(service);
    }

    private void pass() throws Exception {
        service.maintain();
        awaitFinalizer();
    }

    private User owner() { return createUser("scan@test.local", "pass1"); }

    private List<UUID> seed(User owner, int count, String state, boolean cleaned, Instant finished) {
        long folder = folders.getOrCreateRoot(owner).getId();
        List<UUID> ids = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            UUID id = new UUID(i < count / 2 ? 0 : Long.MIN_VALUE, i + 1);
            insert(owner, folder, id, state, cleaned, CREATED, finished);
            ids.add(id);
        }
        return ids;
    }

    private void insert(User owner, long folder, UUID id, String state, boolean cleaned, Instant created, Instant finished) {
        jdbcTemplate.update("""
                insert into upload_sessions(id,user_id,client_request_id,folder_id,original_filename,size,checksum,
                    state,created_at,last_activity_at,finished_at,cleaned)
                values (?,?,?,?,?,2048,?,?,?,?,?,?)
                """, id, owner.getId(), UUID.randomUUID(), folder, id + ".bin", "a".repeat(64), state,
                Timestamp.from(created), Timestamp.from(Instant.now()), finished == null ? null : Timestamp.from(finished), cleaned);
    }

    @Test
    void emptyAndThousandLiveReceiptsUseSameSqlIncludingAvailableFinalizer() throws Exception {
        awaitFinalizer();
        SqlCounter.SQL.clear();
        pass();
        List<String> empty = List.copyOf(SqlCounter.SQL);
        User owner = owner();
        List<UUID> ids = seed(owner, 1000, "CANCELLED", true, Instant.now());
        String token = loginAndGetAccessToken(owner.getEmail(), "pass1");
        clearInvocations(sessions);
        SqlCounter.SQL.clear();
        pass();
        List<String> full = List.copyOf(SqlCounter.SQL);
        System.out.printf("P03.1 measured upload_sessions SQL: empty=%d, live1000=%d%n", empty.size(), full.size());
        assertThat(empty).hasSize(4);
        assertThat(full).hasSize(empty.size()).allSatisfy(sql -> {
            assertThat(sql).doesNotContainIgnoringCase("offset").doesNotContainIgnoringCase("count(");
            assertThat(sql.toLowerCase(Locale.ROOT)).satisfiesAnyOf(
                    value -> assertThat(value).contains("limit 1"),
                    value -> assertThat(value).startsWith("update upload_sessions").contains("finalization_attempts"));
        });
        verify(sessions, never()).findById(any());
        verify(sessions, never()).maintenanceKeys(any(), any(), any(), any(), anyInt());
        verify(sessions, never()).expiredKeys(any(), any(), any(), any(), any(), anyInt());
        verify(sessions, never()).finalizingKeys(any(), any(), any(), any(), anyInt());
        SqlCounter.SQL.clear();
        org.awaitility.Awaitility.await().during(java.time.Duration.ofMillis(600))
                .atMost(java.time.Duration.ofSeconds(2)).untilAsserted(() -> assertThat(SqlCounter.SQL).isEmpty());
        System.out.println("P03.2 idle finalizer SQL between maintenance passes: 0");
        mockMvc.perform(get("/api/v1/upload-sessions/" + ids.get(0)).header("Authorization", authHeader(token)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.state").value("CANCELLED"));
    }

    @Test
    void deletes250EqualTimeReceiptsWithoutSkippingAndPreservesPublishedFile() throws Exception {
        User owner = owner();
        Instant finished = Instant.now().minus(31, ChronoUnit.DAYS).truncatedTo(ChronoUnit.MICROS);
        seed(owner, 249, "CANCELLED", true, finished);
        byte[] bytes = new byte[2048];
        new Random(31).nextBytes(bytes);
        var receipt = service.create(new ru.tbcarus.photocloudserver.model.dto.CreateUploadSessionRequest(
                UUID.randomUUID(), folders.getOrCreateRoot(owner).getId(), "published.bin", bytes.length, sha256(bytes), null), owner);
        service.patch(receipt.id(), owner, 0, bytes.length, new java.io.ByteArrayInputStream(bytes));
        service.complete(receipt.id(), owner);
        awaitFinalizer();
        var published = physicalPath(findFileItem(service.get(receipt.id(), owner).result().getId()));
        jdbcTemplate.update("update upload_sessions set finished_at=? where id=?", Timestamp.from(finished), receipt.id());
        clearInvocations(sessions);
        pass();
        assertThat(sessions.count()).isZero();
        assertThat(Files.readAllBytes(published)).isEqualTo(bytes);
        verify(sessions, times(3)).expiredKeys(any(), any(), any(), any(), any(), eq(100));
    }

    @Test
    void finalizes250EqualTimeCandidatesWithoutSkipping() throws Exception {
        User owner = owner();
        List<UUID> ids = seed(owner, 250, "FINALIZING", false, null);
        byte[] bytes = new byte[2048];
        new Random(250).nextBytes(bytes);
        storage.prepare();
        for (UUID id : ids) Files.write(storage.data(id), bytes);
        jdbcTemplate.update("update upload_sessions set checksum=?, confirmed_offset=2048", sha256(bytes));
        clearInvocations(sessions);
        pass();
        assertThat(jdbcTemplate.queryForObject("select count(*) from upload_sessions where state='COMPLETED' and cleaned", Integer.class)).isEqualTo(250);
        assertThat(fileItemRepository.count()).isEqualTo(250);
        assertThat(sessions.reservedBytes()).isZero();
        verify(sessions, times(3)).finalizingKeys(any(), any(), any(), any(), eq(100));
    }

    @Test
    void busyUuidAndCleanupFailureDoNotBlockLaterPagesAndRetryKeepsReservation() throws Exception {
        User owner = owner();
        List<UUID> ids = seed(owner, 250, "CANCELLED", false, Instant.now());
        UUID busy = ids.get(0), broken = ids.get(1);
        assertThat(locks.acquire(busy)).isTrue();
        doThrow(new IOException("P03.1 injected cleanup failure")).when(storage).clean(broken);
        try {
            pass();
            assertThat(sessions.reservedBytes()).isEqualTo(4096);
            assertThat(jdbcTemplate.queryForObject("select count(*) from upload_sessions where cleaned", Integer.class)).isEqualTo(248);
        } finally { locks.release(busy); reset(storage); }
        pass();
        assertThat(sessions.reservedBytes()).isZero();
        assertThat(sessions.count()).isEqualTo(250);
    }

    @Test
    void upperBoundaryDefersNewCandidatesInAllThreeScans() throws Exception {
        User owner = owner();
        long folder = folders.getOrCreateRoot(owner).getId();
        seed(owner, 250, "CANCELLED", false, Instant.now());
        UUID added = UUID.randomUUID();
        AtomicBoolean once = new AtomicBoolean();
        doAnswer(call -> {
            Object result = mockingDetails(sessions).getMockCreationSettings().getDefaultAnswer().answer(call);
            if (once.compareAndSet(false, true)) insert(owner, folder, added, "CANCELLED", false, CREATED.plusSeconds(1), Instant.now());
            return result;
        }).when(sessions).maintenanceKeys(any(), any(), any(), any(), anyInt());
        pass();
        assertThat(sessions.findById(added).orElseThrow().isCleaned()).isFalse();
        reset(sessions);
        pass();
        assertThat(sessions.findById(added).orElseThrow().isCleaned()).isTrue();

        jdbcTemplate.update("update upload_sessions set finished_at=?", Timestamp.from(CREATED));
        UUID addedReceipt = UUID.randomUUID();
        once.set(false);
        doAnswer(call -> {
            Object result = mockingDetails(sessions).getMockCreationSettings().getDefaultAnswer().answer(call);
            if (once.compareAndSet(false, true)) insert(owner, folder, addedReceipt, "CANCELLED", true, CREATED, CREATED.plusSeconds(1));
            return result;
        }).when(sessions).expiredKeys(any(), any(), any(), any(), any(), anyInt());
        pass();
        assertThat(sessions.findById(addedReceipt)).isPresent();
        reset(sessions);
        pass();
        assertThat(sessions.count()).isZero();

        seed(owner, 250, "FINALIZING", false, null);
        UUID addedFinalizer = UUID.randomUUID();
        once.set(false);
        doAnswer(call -> {
            Object result = mockingDetails(sessions).getMockCreationSettings().getDefaultAnswer().answer(call);
            if (once.compareAndSet(false, true)) insert(owner, folder, addedFinalizer, "FINALIZING", false, CREATED.plusSeconds(1), null);
            return result;
        }).when(sessions).finalizingKeys(any(), any(), any(), any(), anyInt());
        pass();
        assertThat(sessions.findById(addedFinalizer).orElseThrow().getState()).isEqualTo(UploadSession.State.FINALIZING);
        reset(sessions);
        pass();
        assertThat(sessions.findById(addedFinalizer).orElseThrow().getState()).isEqualTo(UploadSession.State.FAILED);
    }

    @Test
    void rechecksStateAfterSelectionAndKeepsFixedStrictTtlBoundary() throws Exception {
        User owner = owner();
        Instant cutoff = Instant.now().minus(properties.getResultTtl()).truncatedTo(ChronoUnit.MICROS);
        List<UUID> ids = seed(owner, 3, "CANCELLED", true, cutoff.minusSeconds(1));
        UUID changed = ids.get(0);
        doAnswer(call -> {
            Object result = mockingDetails(sessions).getMockCreationSettings().getDefaultAnswer().answer(call);
            jdbcTemplate.update("update upload_sessions set finished_at=? where id=?", Timestamp.from(Instant.now()), changed);
            jdbcTemplate.update("update upload_sessions set cleaned=false where id=?", ids.get(1));
            jdbcTemplate.update("update upload_sessions set state='UPLOADING', cleaned=false, finished_at=null where id=?", ids.get(2));
            return result;
        }).when(sessions).expiredKeys(any(), any(), any(), any(), any(), anyInt());
        pass();
        assertThat(sessions.findById(changed)).isPresent();
        assertThat(sessions.count()).isEqualTo(3);
        reset(sessions);
        jdbcTemplate.update("update upload_sessions set state='CANCELLED', cleaned=true, finished_at=?", Timestamp.from(cutoff));
        assertThat(sessions.expiredUpper(cutoff)).isEmpty();
        assertThat(sessions.expiredUpper(cutoff.plus(1, ChronoUnit.MICROS))).isPresent();

        jdbcTemplate.execute("delete from upload_sessions");
        UUID finalizing = seed(owner, 1, "FINALIZING", false, null).get(0);
        doAnswer(call -> {
            Object result = mockingDetails(sessions).getMockCreationSettings().getDefaultAnswer().answer(call);
            service.cancel(finalizing, owner);
            return result;
        }).when(sessions).finalizingKeys(any(), any(), any(), any(), anyInt());
        pass();
        assertThat(service.get(finalizing, owner).state()).isEqualTo(UploadSession.State.CANCELLED);
        assertThat(fileItemRepository.count()).isZero();
    }

    @Test
    void maintenanceRecoversPatchAndExpiresInactiveFinalizing() throws Exception {
        User owner = owner();
        List<UUID> ids = seed(owner, 2, "UPLOADING", false, null);
        storage.prepare();
        Files.write(storage.data(ids.get(0)), new byte[123]);
        Files.write(storage.chunk(ids.get(0)), new byte[45]);
        jdbcTemplate.update("update upload_sessions set state='FINALIZING', last_activity_at=? where id=?",
                Timestamp.from(Instant.now().minus(31, ChronoUnit.DAYS)), ids.get(1));
        pass();
        assertThat(Files.size(storage.data(ids.get(0)))).isZero();
        assertThat(Files.exists(storage.chunk(ids.get(0)))).isFalse();
        assertThat(service.get(ids.get(1), owner).state()).isEqualTo(UploadSession.State.EXPIRED);
        assertThat(sessions.findById(ids.get(1)).orElseThrow().isCleaned()).isTrue();
    }

    @Test
    void maintenanceRechecksCancellationAndExpiryUsesOneCutoffAcrossPages() throws Exception {
        User owner = owner();
        UUID active = seed(owner, 1, "UPLOADING", false, null).get(0);
        doAnswer(call -> {
            Object result = mockingDetails(sessions).getMockCreationSettings().getDefaultAnswer().answer(call);
            service.cancel(active, owner);
            return result;
        }).when(sessions).maintenanceKeys(any(), any(), any(), any(), anyInt());
        pass();
        verify(storage, never()).reconcile(any());
        reset(sessions);
        jdbcTemplate.execute("delete from upload_sessions");
        List<UUID> ids = seed(owner, 250, "CANCELLED", true, Instant.now().minus(31, ChronoUnit.DAYS));
        AtomicBoolean once = new AtomicBoolean();
        List<Instant> cutoffs = new ArrayList<>();
        doAnswer(call -> {
            Instant cutoff = call.getArgument(0);
            cutoffs.add(cutoff);
            Object result = mockingDetails(sessions).getMockCreationSettings().getDefaultAnswer().answer(call);
            if (once.compareAndSet(false, true)) {
                jdbcTemplate.update("update upload_sessions set finished_at=? where id=?", Timestamp.from(cutoff), ids.get(0));
                jdbcTemplate.update("update upload_sessions set finished_at=? where id=?", Timestamp.from(cutoff.plus(1, ChronoUnit.MICROS)), ids.get(120));
            }
            return result;
        }).when(sessions).expiredKeys(any(), any(), any(), any(), any(), anyInt());
        pass();
        assertThat(cutoffs).hasSize(3).containsOnly(cutoffs.get(0));
        assertThat(sessions.findAll()).extracting(UploadSession::getId).containsExactlyInAnyOrder(ids.get(0), ids.get(120));
        reset(sessions);
        pass();
        assertThat(sessions.count()).isZero();
    }

    @Test
    void postgresOrdersUnsignedUuidsAndUsesPartialIndexes() {
        User owner = owner();
        List<UUID> ids = seed(owner, 1000, "CANCELLED", true, Instant.now());
        jdbcTemplate.execute("analyze upload_sessions");
        String pending = explain("select id,created_at from upload_sessions where cleaned=false order by created_at desc,id desc limit 1");
        String finalizing = explain("select id,created_at from upload_sessions where state='FINALIZING' order by created_at desc,id desc limit 1");
        String expired = explain("select id,finished_at from upload_sessions where cleaned=true and state in ('COMPLETED','CANCELLED','FAILED','EXPIRED') and finished_at < now() - interval '30 days' order by finished_at desc,id desc limit 1");
        assertThat(pending).contains("upload_sessions_maintenance_scan");
        assertThat(finalizing).contains("upload_sessions_finalizing_scan");
        assertThat(expired).contains("upload_sessions_result_scan");
        jdbcTemplate.execute("update upload_sessions set cleaned=false");
        ScanKey upper = sessions.maintenanceUpper().orElseThrow();
        List<UUID> actual = new ArrayList<>();
        Instant afterTime = null;
        UUID afterId = null;
        for (int page = 0; page < 10; page++) {
            List<ScanKey> batch = sessions.maintenanceKeys(afterTime, afterId, upper.getTime(), upper.getId(), 100);
            assertThat(batch).hasSize(100);
            actual.addAll(batch.stream().map(ScanKey::getId).toList());
            afterTime = batch.get(99).getTime();
            afterId = batch.get(99).getId();
        }
        assertThat(actual).containsExactlyElementsOf(ids);
        jdbcTemplate.execute("analyze upload_sessions");
        String pagePlan = explainPrepared("maintenanceKeys", false);
        assertThat(pagePlan).contains("upload_sessions_maintenance_scan").doesNotContain("Sort");
        jdbcTemplate.execute("update upload_sessions set state='FINALIZING', finished_at=null");
        jdbcTemplate.execute("analyze upload_sessions");
        assertThat(explainPrepared("finalizingKeys", false))
                .contains("upload_sessions_finalizing_scan").doesNotContain("Sort");
        jdbcTemplate.execute("update upload_sessions set state='CANCELLED', cleaned=true, finished_at='2026-01-01T00:00:00Z'");
        jdbcTemplate.execute("analyze upload_sessions");
        assertThat(explainPrepared("expiredKeys", true))
                .contains("upload_sessions_result_scan").doesNotContain("Sort");
    }

    private String explainPrepared(String method, boolean expiry) {
        String query = Arrays.stream(UploadSessionRepository.class.getMethods())
                .filter(candidate -> candidate.getName().equals(method)).findFirst().orElseThrow()
                .getAnnotation(org.springframework.data.jpa.repository.Query.class).value()
                .replace(":afterTime", "$1").replace(":afterId", "$2")
                .replace(":upperTime", "$3").replace(":upperId", "$4")
                .replace(":limit", "$5").replace(":cutoff", "$6");
        String plan = jdbcTemplate.execute((org.springframework.jdbc.core.ConnectionCallback<String>) connection -> {
            try (var statement = connection.createStatement()) {
                statement.execute("set plan_cache_mode=force_generic_plan");
                try {
                    statement.execute("prepare p031(timestamptz,uuid,timestamptz,uuid,int"
                            + (expiry ? ",timestamptz" : "") + ") as " + query);
                    try (var result = statement.executeQuery("explain (analyze,buffers) execute p031("
                            + "'2026-01-01T00:00:00Z','00000000-0000-0000-0000-000000000064',"
                            + "'2026-01-01T00:00:00Z','80000000-0000-0000-0000-0000000003e8',100"
                            + (expiry ? ",'2026-02-01T00:00:00Z'" : "") + ")")) {
                        List<String> lines = new ArrayList<>();
                        while (result.next()) lines.add(result.getString(1));
                        return String.join("\n", lines);
                    } finally { statement.execute("deallocate p031"); }
                } finally { statement.execute("reset plan_cache_mode"); }
            }
        });
        System.out.println("P03.1 PostgreSQL generic plan (" + method + "):\n" + plan);
        assertThat(plan).contains("Index Cond:", "COALESCE($1", "rows=100 loops=1");
        return plan;
    }

    private String explain(String query) {
        String plan = String.join("\n", jdbcTemplate.queryForList("explain (analyze, buffers) " + query, String.class));
        System.out.println("P03.1 PostgreSQL plan:\n" + plan);
        return plan;
    }
}
