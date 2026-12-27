package ru.tbcarus.photocloudserver.service;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;
import ru.tbcarus.photocloudserver.model.FileItem;
import ru.tbcarus.photocloudserver.model.StoredObject;
import ru.tbcarus.photocloudserver.model.User;
import ru.tbcarus.photocloudserver.repository.FileItemRepository;
import ru.tbcarus.photocloudserver.repository.FolderRepository;
import ru.tbcarus.photocloudserver.repository.UserRepository;
import ru.tbcarus.photocloudserver.service.storage.LibraryStorage;
import ru.tbcarus.photocloudserver.service.storage.StoragePathResolver;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class PendingDeleteCleanerTest {
    @TempDir Path root;
    @Mock FileItemRepository files;
    @Mock FolderRepository folders;
    @Mock UserRepository users;
    @Mock FolderService folderService;
    @Mock FileItemService fileService;
    @Mock LibraryStorage storage;
    @Mock StoragePathResolver paths;
    @Mock PlatformTransactionManager transactions;
    @InjectMocks PendingDeleteCleaner cleaner;
    Path pending;

    @BeforeEach
    void setUp() throws Exception {
        pending = Files.createDirectory(root.resolve(".pending-delete"));
        when(paths.resolvePendingDelete()).thenReturn(pending);
        lenient().when(transactions.getTransaction(any())).thenAnswer(call -> new SimpleTransactionStatus());
        lenient().when(users.getReferenceById(1L)).thenReturn(new User());
    }

    private FileItem retained(long id, long size) throws Exception {
        Path entry = pending.resolve("file-" + id);
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        byte[] buffer = new byte[8192];
        java.util.Arrays.fill(buffer, (byte) id);
        try (var output = Files.newOutputStream(entry)) {
            for (long left = size; left > 0;) {
                int count = (int) Math.min(left, buffer.length);
                output.write(buffer, 0, count);
                digest.update(buffer, 0, count);
                left -= count;
            }
        }
        StoredObject object = StoredObject.builder().size(size)
                .checksum(HexFormat.of().formatHex(digest.digest())).build();
        FileItem file = new FileItem();
        file.setStoredObject(object);
        when(files.findOwnerId(id)).thenReturn(Optional.of(1L));
        when(files.findWithRelationsById(id)).thenReturn(Optional.of(file));
        when(storage.physicalPath(file)).thenReturn(root.resolve("original-" + id));
        return file;
    }

    @ParameterizedTest
    @ValueSource(longs = {3, 52428800, 52428801})
    void verifiesStoredSizeWithoutUploadLimit(long size) throws Exception {
        FileItem file = retained(1, size);
        cleaner.clean();
        verify(folderService).lockUserTree(any());
        verify(fileService).deleteRecords(file);
        assertThat(pending.resolve("file-1")).doesNotExist();
        cleaner.clean();
        verify(fileService, times(1)).deleteRecords(file);
    }

    @ParameterizedTest
    @ValueSource(strings = {"short", "long", "hash", "occupied", "directory"})
    void mismatchPreservesDataAndContinues(String defect) throws Exception {
        FileItem bad = retained(1, 4);
        Path entry = pending.resolve("file-1");
        switch (defect) {
            case "short" -> Files.write(entry, new byte[3]);
            case "long" -> Files.write(entry, new byte[5]);
            case "hash" -> Files.write(entry, new byte[4]);
            case "occupied" -> Files.writeString(root.resolve("original-1"), "keep");
            case "directory" -> { Files.delete(entry); Files.createDirectory(entry); }
        }
        FileItem good = retained(2, 4);
        cleaner.clean();
        verify(fileService, never()).deleteRecords(bad);
        verify(fileService).deleteRecords(good);
        assertThat(entry).exists();
        assertThat(pending.resolve("file-2")).doesNotExist();
        if (defect.equals("occupied")) assertThat(Files.readString(root.resolve("original-1"))).isEqualTo("keep");
    }

    @Test
    void matchingLargeSizeStillRequiresActualChecksum() throws Exception {
        FileItem file = retained(1, 52428801);
        try (var bytes = new java.io.RandomAccessFile(pending.resolve("file-1").toFile(), "rw")) {
            bytes.seek(52428800);
            bytes.write(99);
        }
        cleaner.clean();
        verify(fileService, never()).deleteRecords(file);
        assertThat(pending.resolve("file-1")).exists();
    }

    @Test
    void committedDeletionDoesNotReadContent() throws Exception {
        Path entry = Files.writeString(pending.resolve("file-1"), "committed");
        when(files.findOwnerId(1L)).thenReturn(Optional.empty());
        cleaner.clean();
        assertThat(entry).doesNotExist();
        verifyNoInteractions(fileService, transactions);
    }

    @ParameterizedTest
    @ValueSource(strings = {"error", "shrinking", "growing"})
    void readFailureOrChangedLengthDoesNotReleaseRecord(String mode) throws Exception {
        FileItem bad = retained(1, 4);
        FileItem good = retained(2, 4);
        Path entry = pending.resolve("file-1");
        int[] reads = {0};
        InputStream input = new InputStream() {
            @Override public int read() throws IOException {
                if (++reads[0] > 8192) throw new AssertionError("Unbounded read");
                if (mode.equals("error")) throw new IOException("read failed");
                if (mode.equals("shrinking") && reads[0] > 3) return -1;
                return 1;
            }
        };
        // При укорочении даже совпавшая сумма не заменяет проверку реально прочитанного размера.
        if (mode.equals("shrinking")) {
            bad.getStoredObject().setChecksum(HexFormat.of().formatHex(
                    MessageDigest.getInstance("SHA-256").digest(new byte[]{1, 1, 1})));
        }
        try (var nio = mockStatic(Files.class, CALLS_REAL_METHODS)) {
            nio.when(() -> Files.newInputStream(entry, LinkOption.NOFOLLOW_LINKS)).thenReturn(input);
            cleaner.clean();
        }
        verify(fileService, never()).deleteRecords(bad);
        verify(fileService).deleteRecords(good);
        assertThat(entry).exists();
        assertThat(pending.resolve("file-2")).doesNotExist();
        assertThat(reads[0]).isPositive().isLessThanOrEqualTo(8192);
    }
}
