package ru.tbcarus.photocloudserver.integration;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.io.*;
import java.net.*;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.MessageDigest;
import java.sql.DriverManager;
import java.time.Duration;
import java.util.*;

import static org.assertj.core.api.Assertions.*;

// Реальный COMMIT, аварийное завершение JVM и потеря ответа через TCP-прокси.
@Testcontainers
class PendingDeleteProcessSmokeTest {
    @Container static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine");
    @TempDir Path workspace;
    private final ObjectMapper mapper = new ObjectMapper();
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
    private Process server;
    private java.util.concurrent.CompletableFuture<Void> logCopy;
    private int port;
    private int starts;
    private String token;

    @Test
    void restartFinishesRolledBackDeleteAndLostCommittedResponseDoesNotDeleteIndependentCopyEarly() throws Exception {
        try {
            start();
            String hash = new BCryptPasswordEncoder().encode("pass1");
            sql("INSERT INTO users(email,password,enabled,banned) VALUES ('delete-smoke@test.local','" + hash + "',true,false)");
            long userId = count("SELECT id FROM users WHERE email='delete-smoke@test.local'");
            sql("INSERT INTO user_roles(user_id,role) VALUES (" + userId + ",'USER')");
            token = json(send("POST", "/api/v1/auth/login", "application/json",
                    mapper.writeValueAsBytes(Map.of("email", "delete-smoke@test.local", "password", "pass1"))))
                    .get("accessToken").asText();
            long root = json(send("GET", "/api/v1/folders/root", null, null)).get("id").asLong();
            Path upload = workspace.resolve("upload.bin");
            try (RandomAccessFile file = new RandomAccessFile(upload.toFile(), "rw")) { file.setLength(52428800); }
            long id = json(uploadMultipart(upload, root)).get("id").asLong();
            Path source = workspace.resolve("storage/" + userId + "/files/multipart.bin");
            // Эквивалент готового resumable-объекта выше multipart-порога; обе суммы БД согласованы.
            Files.write(source, new byte[]{42}, StandardOpenOption.APPEND);
            String checksum;
            try (InputStream input = Files.newInputStream(source)) {
                checksum = ru.tbcarus.photocloudserver.util.FileUtils.writeAndCalculateSHA256(
                        input, OutputStream.nullOutputStream(), 52428801).checksum();
            }
            long stored = count("SELECT stored_object_id FROM file_item WHERE id=" + id);
            sql("UPDATE stored_object SET size=52428801,checksum='" + checksum + "' WHERE id=" + stored);
            sql("UPDATE file_item SET checksum='" + checksum + "' WHERE id=" + id);
            long copyId = json(send("POST", "/api/v1/files/" + id + "/copy", "application/json",
                    mapper.writeValueAsBytes(Map.of("targetFolderId", root, "originalName", "independent.bin"))))
                    .get("id").asLong();
            long copyStored = count("SELECT stored_object_id FROM file_item WHERE id=" + copyId);
            assertThat(copyStored).isNotEqualTo(stored);
            sql("INSERT INTO file_item(user_id,folder_id,stored_object_id,checksum,original_name,captured_at,uploaded_at) "
                    + "SELECT user_id,folder_id,stored_object_id,checksum,'reference.bin',captured_at,uploaded_at FROM file_item WHERE id=" + id);
            assertThat(count("SELECT count(*) FROM file_item WHERE stored_object_id=" + stored)).isEqualTo(2);
            sql("CREATE FUNCTION p02_commit_gate() RETURNS trigger AS $$ BEGIN PERFORM pg_sleep(60); RETURN OLD; END $$ LANGUAGE plpgsql");
            sql("CREATE CONSTRAINT TRIGGER p02_commit_gate AFTER DELETE ON file_item DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION p02_commit_gate()");
            int deletingPort = port;
            var deletion = http.sendAsync(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + deletingPort + "/api/v1/files/" + id))
                    .timeout(Duration.ofSeconds(80)).header("Authorization", "Bearer " + token).DELETE().build(), HttpResponse.BodyHandlers.ofByteArray());
            Path pending = workspace.resolve("storage/.pending-delete/file-" + id);
            await(() -> Files.isRegularFile(pending));
            assertThat(source).doesNotExist();
            assertThat(Files.size(pending)).isEqualTo(52428801);
            assertThat(count("SELECT count(*) FROM file_item WHERE stored_object_id=" + stored)).isEqualTo(2);
            kill();
            try { deletion.get(10, java.util.concurrent.TimeUnit.SECONDS); fail("DELETE received a response before forced termination"); }
            catch (java.util.concurrent.ExecutionException expected) { assertThat(expected.getCause()).isInstanceOf(IOException.class); }
            assertThat(count("SELECT count(*) FROM file_item WHERE stored_object_id=" + stored)).isEqualTo(2);
            assertThat(pending).exists();
            sql("DROP TRIGGER p02_commit_gate ON file_item");
            sql("DROP FUNCTION p02_commit_gate()");
            start();
            await(() -> count("SELECT count(*) FROM stored_object WHERE id=" + stored) == 0 && !Files.exists(pending));
            assertThat(count("SELECT count(*) FROM file_item WHERE stored_object_id=" + stored)).isZero();
            assertThat(source).doesNotExist();
            Path independent = workspace.resolve("storage/" + userId + "/files/independent.bin");
            assertThat(Files.size(independent)).isEqualTo(52428801);
            var downloaded = send("GET", "/api/v1/files/" + copyId + "/download", null, null);
            assertThat(downloaded.statusCode()).isEqualTo(200);
            assertThat(HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(downloaded.body()))).isEqualTo(checksum);
            assertThat(count("SELECT count(*) FROM file_item WHERE id=" + copyId)).isEqualTo(1);
            System.out.println("Rollback recovered after real restart; both references removed; independent copy and checksum preserved");

            loseDeleteResponse(copyId);
            assertThat(count("SELECT count(*) FROM file_item WHERE id=" + copyId)).isZero();
            assertThat(count("SELECT count(*) FROM stored_object WHERE id=" + copyStored)).isZero();
            assertThat(independent).doesNotExist();
            Path committed = workspace.resolve("storage/.pending-delete/file-" + copyId);
            assertThat(committed).exists();
            kill();
            // Записи уже нет: очистка не должна требовать повторного хеширования содержимого.
            Files.writeString(committed, "committed bytes no longer require a checksum");
            start();
            await(() -> !Files.exists(committed));
            assertThat(send("GET", "/api/v1/files/" + copyId + "/download", null, null).statusCode()).isEqualTo(404);
            assertThat(count("SELECT count(*) FROM file_item")).isZero();
            assertThat(count("SELECT count(*) FROM stored_object")).isZero();
            System.out.println("204 discarded by TCP proxy; client received zero response bytes; committed deletion cleaned after another real restart");
        } finally {
            kill();
            Path logs = Path.of("build/p02/delete-process");
            Files.createDirectories(logs);
            try (var files = Files.list(workspace)) {
                for (Path file : files.filter(p -> p.toString().endsWith(".log")).toList())
                    Files.copy(file, logs.resolve(file.getFileName()), StandardCopyOption.REPLACE_EXISTING);
            }
        }
    }

    private void loseDeleteResponse(long id) throws Exception {
        try (ServerSocket proxy = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            proxy.setSoTimeout(10000);
            var forwarding = java.util.concurrent.CompletableFuture.runAsync(() -> {
                try (Socket client = proxy.accept(); Socket upstream = new Socket("127.0.0.1", port)) {
                    client.setSoTimeout(10000);
                    upstream.setSoTimeout(10000);
                    ByteArrayOutputStream request = new ByteArrayOutputStream();
                    int b;
                    while ((b = client.getInputStream().read()) != -1) {
                        request.write(b);
                        if (request.toString(StandardCharsets.US_ASCII).endsWith("\r\n\r\n")) break;
                    }
                    upstream.getOutputStream().write(request.toByteArray());
                    upstream.getOutputStream().flush();
                    byte[] response = upstream.getInputStream().readAllBytes();
                    assertThat(new String(response, StandardCharsets.US_ASCII)).startsWith("HTTP/1.1 204");
                    // Ответ получен прокси после COMMIT, но ни одного байта клиенту не передаётся.
                } catch (IOException ex) { throw new UncheckedIOException(ex); }
            });
            try (Socket client = new Socket(InetAddress.getLoopbackAddress(), proxy.getLocalPort())) {
                client.setSoTimeout(15000);
                client.getOutputStream().write(("DELETE /api/v1/files/" + id + " HTTP/1.1\r\nHost: localhost\r\nAuthorization: Bearer "
                        + token + "\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
                client.getOutputStream().flush();
                assertThat(client.getInputStream().readAllBytes()).isEmpty();
            }
            forwarding.get(15, java.util.concurrent.TimeUnit.SECONDS);
        }
    }

    private void sql(String sql) throws Exception {
        try (var connection = DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
             var statement = connection.createStatement()) { statement.execute(sql); }
    }

    private long count(String sql) throws Exception {
        try (var connection = DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
             var statement = connection.createStatement(); var result = statement.executeQuery(sql)) {
            assertThat(result.next()).isTrue();
            return result.getLong(1);
        }
    }

    private void await(java.util.concurrent.Callable<Boolean> condition) throws Exception {
        long deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos();
        while (System.nanoTime() < deadline) {
            if (condition.call()) return;
            Thread.sleep(100);
        }
        throw new AssertionError("Expected database/filesystem state was not reached");
    }

    private JsonNode json(HttpResponse<byte[]> response) throws IOException {
        assertThat(response.statusCode()).isBetween(200, 202);
        return mapper.readTree(response.body());
    }

    private void start() throws Exception {
        try (ServerSocket socket = new ServerSocket(0)) { port = socket.getLocalPort(); }
        assertThat(port).isNotEqualTo(8080);
        Path log = workspace.resolve("server-" + (++starts) + ".log");
        List<String> arguments = List.of("-cp", System.getProperty("photocloud.test.classpath"),
                "ru.tbcarus.photocloudserver.PhotoCloudServerApplication", "--spring.profiles.active=test", "--server.port=" + port,
                "--spring.datasource.url=" + POSTGRES.getJdbcUrl(), "--spring.datasource.username=" + POSTGRES.getUsername(),
                "--spring.datasource.password=" + POSTGRES.getPassword(), "--storage.root=" + workspace.resolve("storage"),
                "--storage.temp-dir=" + workspace.resolve("storage/tmp"), "--storage.max-file-size-bytes=52428800",
                "--upload.maintenance-interval=PT10S", "--logging.level.root=WARN");
        Path argFile = workspace.resolve("java-" + starts + ".args");
        Files.write(argFile, arguments.stream().map(value -> "\"" + value.replace("\\", "/").replace("\"", "\\\"") + "\"").toList());
        Files.createFile(log);
        server = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(), "@" + argFile)
                .directory(workspace.toFile()).redirectErrorStream(true).start();
        Process started = server;
        // Родитель явно закрывает журнал до удаления @TempDir: ожидания процесса на Windows недостаточно.
        logCopy = java.util.concurrent.CompletableFuture.runAsync(() -> {
            try (InputStream input = started.getInputStream(); OutputStream output = Files.newOutputStream(log)) {
                input.transferTo(output);
            } catch (IOException ex) { throw new UncheckedIOException(ex); }
        });
        long deadline = System.nanoTime() + Duration.ofSeconds(90).toNanos();
        while (System.nanoTime() < deadline && server.isAlive()) {
            try { if (send("GET", "/api/v1/test", null, null).statusCode() == 200) {
                System.out.println("Isolated Server started: pid=" + server.pid() + ", port=" + port + ", storage=" + workspace.resolve("storage"));
                return;
            } } catch (IOException ignored) { }
            Thread.sleep(200);
        }
        throw new AssertionError("Isolated Server did not start: " + Files.readString(log));
    }

    private void kill() throws Exception {
        if (server != null) {
            long killedPid = server.pid();
            server.destroyForcibly();
            assertThat(server.waitFor(15, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            assertThat(ProcessHandle.of(killedPid).map(ProcessHandle::isAlive).orElse(false)).isFalse();
            System.out.println("Server process terminated: pid=" + killedPid);
            server = null;
            logCopy.get(10, java.util.concurrent.TimeUnit.SECONDS);
        }
    }

    private HttpResponse<byte[]> send(String method, String path, String contentType, byte[] body) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path)).timeout(Duration.ofSeconds(10));
        if (token != null) request.header("Authorization", "Bearer " + token);
        if (contentType != null) request.header("Content-Type", contentType);
        return http.send(request.method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofByteArray(body)).build(),
                HttpResponse.BodyHandlers.ofByteArray());
    }

    private HttpResponse<byte[]> uploadMultipart(Path file, long folderId) throws Exception {
        String boundary = "photocloud-smoke-boundary";
        String prefix = "--" + boundary + "\r\nContent-Disposition: form-data; name=\"folderId\"\r\n\r\n" + folderId
                + "\r\n--" + boundary + "\r\nContent-Disposition: form-data; name=\"file\"; filename=\"multipart.bin\""
                + "\r\nContent-Type: application/octet-stream\r\n\r\n";
        HttpRequest.BodyPublisher body = HttpRequest.BodyPublishers.concat(HttpRequest.BodyPublishers.ofString(prefix),
                HttpRequest.BodyPublishers.ofFile(file), HttpRequest.BodyPublishers.ofString("\r\n--" + boundary + "--\r\n"));
        return http.send(HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/api/v1/files/upload"))
                .timeout(Duration.ofSeconds(30)).header("Authorization", "Bearer " + token)
                .header("Content-Type", "multipart/form-data; boundary=" + boundary).POST(body).build(),
                HttpResponse.BodyHandlers.ofByteArray());
    }

}
