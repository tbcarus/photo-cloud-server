package ru.tbcarus.photocloudserver.integration;

import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import ru.tbcarus.photocloudserver.model.UploadSession;
import ru.tbcarus.photocloudserver.model.User;
import ru.tbcarus.photocloudserver.model.dto.CreateUploadSessionRequest;
import ru.tbcarus.photocloudserver.model.dto.FileItemDto;
import ru.tbcarus.photocloudserver.model.dto.UploadSessionDto;
import ru.tbcarus.photocloudserver.repository.UploadSessionRepository;
import ru.tbcarus.photocloudserver.service.FolderService;
import ru.tbcarus.photocloudserver.service.upload.UploadSessionService;

import java.io.ByteArrayInputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.UUID;

import static org.assertj.core.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class VideoCaptureIntegrationTest extends AbstractIntegrationTest {
    @Autowired UploadSessionService sessionsService;
    @Autowired UploadSessionRepository sessions;
    @Autowired FolderService folders;
    @Autowired EntityManager entityManager;

    private static byte[] mp4(int size) {
        ByteBuffer buffer = ByteBuffer.allocate(size);
        buffer.putInt(24).put("ftypisom".getBytes(StandardCharsets.US_ASCII));
        buffer.putInt(0).put("isomiso2".getBytes(StandardCharsets.US_ASCII));
        return buffer.array();
    }

    @Test
    void multipartVideoUsesUtcCaptureTimeAndKeepsFallbackAndDuplicate() throws Exception {
        User owner = createUser(UUID.randomUUID() + "@test.local", "pass1");
        String token = loginAndGetAccessToken(owner.getEmail(), "pass1");
        byte[] bytes = mp4(128);
        String url = "/api/v1/files/upload";
        FileItemDto first = objectMapper.readValue(mockMvc.perform(multipart(url)
                .file(filePart("movie.mp4", "video/mp4", bytes))
                .param("capturedAt", "2024-01-01T00:30:00+03:00")
                .header("Authorization", authHeader(token)))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(), FileItemDto.class);
        assertThat(first.getCapturedAt()).isEqualTo(LocalDateTime.parse("2023-12-31T21:30:00"));
        assertThat(findFileItem(first.getId()).getStoredObject().getFilePath()).endsWith("/2023");

        FileItemDto duplicate = objectMapper.readValue(mockMvc.perform(multipart("/api/v1/files")
                .file(filePart("other.mp4", "video/mp4", bytes))
                .param("capturedAt", "2025-01-01T00:00:00Z")
                .header("Authorization", authHeader(token)))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(), FileItemDto.class);
        assertThat(duplicate.getId()).isEqualTo(first.getId());
        assertThat(duplicate.getCapturedAt()).isEqualTo(first.getCapturedAt());

        FileItemDto noDate = objectMapper.readValue(mockMvc.perform(multipart("/api/v1/files")
                .file(filePart("undated.mp4", "video/mp4", mp4(129)))
                .header("Authorization", authHeader(token)))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(), FileItemDto.class);
        assertThat(noDate.getCapturedAt()).isEqualTo(noDate.getUploadedAt());
        mockMvc.perform(multipart(url).file(filePart("bad.mp4", "video/mp4", mp4(130)))
                .param("capturedAt", "2024-02-30T10:00:00Z")
                .header("Authorization", authHeader(token)))
                .andExpect(status().isBadRequest());
    }

    @Test
    void multipartVideoDateAlsoReachesLibraryAndManagedSafFolder() throws Exception {
        User owner = createUser(UUID.randomUUID() + "@test.local", "pass1");
        String token = loginAndGetAccessToken(owner.getEmail(), "pass1");
        long root = folders.getOrCreateRoot(owner).getId();
        FileItemDto library = objectMapper.readValue(mockMvc.perform(multipart("/api/v1/files/upload")
                .file(filePart("library.mp4", "video/mp4", mp4(256)))
                .param("folderId", Long.toString(root))
                .param("capturedAt", "2024-07-02T10:00:00Z")
                .header("Authorization", authHeader(token)))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(), FileItemDto.class);
        assertThat(library.getFolderId()).isEqualTo(root);
        assertThat(library.getCapturedAt()).isEqualTo(LocalDateTime.parse("2024-07-02T10:00:00"));
        assertThat(findFileItem(library.getId()).getStoredObject().getFilePath()).isNull();

        UUID source = UUID.randomUUID();
        long managed = folders.createBackupSource(owner, "Videos", source).getId();
        FileItemDto saf = objectMapper.readValue(mockMvc.perform(multipart("/api/v1/files/upload")
                .file(filePart("saf.mp4", "video/mp4", mp4(257)))
                .param("folderId", Long.toString(managed))
                .param("backupSource", source.toString())
                .param("capturedAt", "2024-07-02T13:00:00+03:00")
                .header("Authorization", authHeader(token)))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(), FileItemDto.class);
        assertThat(saf.getFolderId()).isEqualTo(managed);
        assertThat(saf.getCapturedAt()).isEqualTo(library.getCapturedAt());
    }

    @Test
    void resumablePersistsCaptureTimeUntilFinalizationAndRejectsChangedRetry() throws Exception {
        User owner = createUser(UUID.randomUUID() + "@test.local", "pass1");
        long camera = folders.getOrCreateCamera(owner).getId();
        byte[] bytes = mp4(2048);
        CreateUploadSessionRequest request = new CreateUploadSessionRequest(UUID.randomUUID(), camera,
                "movie.mp4", bytes.length, sha256(bytes), null, "2024-01-01T00:30:00+03:00");
        UploadSessionDto created = sessionsService.create(request, owner);
        assertThat(created.capturedAt().toString()).isEqualTo("2023-12-31T21:30:00Z");
        assertThat(sessionsService.create(new CreateUploadSessionRequest(request.clientRequestId(), camera,
                request.originalFilename(), request.size(), request.checksum(), null, "2023-12-31T21:30:00Z"), owner).id())
                .isEqualTo(created.id());
        assertThatThrownBy(() -> sessionsService.create(new CreateUploadSessionRequest(request.clientRequestId(), camera,
                request.originalFilename(), request.size(), request.checksum(), null, "2023-12-31T21:30:01Z"), owner))
                .hasMessage("REQUEST_MISMATCH");
        assertThatThrownBy(() -> sessionsService.create(new CreateUploadSessionRequest(request.clientRequestId(), camera,
                request.originalFilename(), request.size(), request.checksum(), null, "not-a-date"), owner))
                .isInstanceOf(IllegalArgumentException.class);

        sessions.flush();
        entityManager.clear();
        assertThat(sessions.findById(created.id()).orElseThrow().getCapturedAt()).isEqualTo(created.capturedAt());
        sessionsService.patch(created.id(), owner, 0, bytes.length, new ByteArrayInputStream(bytes));
        assertThat(sessionsService.complete(created.id(), owner).state()).isEqualTo(UploadSession.State.FINALIZING);
        ru.tbcarus.photocloudserver.service.upload.FinalizationTestSupport.awaitIdle(sessionsService);
        UploadSessionDto completed = sessionsService.get(created.id(), owner);
        assertThat(completed.state()).isEqualTo(UploadSession.State.COMPLETED);
        assertThat(completed.result().getCapturedAt()).isEqualTo(LocalDateTime.parse("2023-12-31T21:30:00"));
        assertThat(findFileItem(completed.result().getId()).getStoredObject().getFilePath()).endsWith("/2023");
        assertThat(sessionsService.complete(created.id(), owner).result()).isEqualTo(completed.result());
        assertThat(findFileItem(completed.result().getId()).getCapturedAt()).isEqualTo(completed.result().getCapturedAt());

        CreateUploadSessionRequest duplicateRequest = new CreateUploadSessionRequest(UUID.randomUUID(), camera,
                "same-bytes.mp4", bytes.length, sha256(bytes), null, "2025-01-01T00:00:00Z");
        UploadSessionDto duplicateSession = sessionsService.create(duplicateRequest, owner);
        sessionsService.patch(duplicateSession.id(), owner, 0, bytes.length, new ByteArrayInputStream(bytes));
        sessionsService.complete(duplicateSession.id(), owner);
        ru.tbcarus.photocloudserver.service.upload.FinalizationTestSupport.awaitIdle(sessionsService);
        FileItemDto duplicate = sessionsService.get(duplicateSession.id(), owner).result();
        assertThat(duplicate.getId()).isEqualTo(completed.result().getId());
        assertThat(duplicate.getCapturedAt()).isEqualTo(completed.result().getCapturedAt());
    }
}
