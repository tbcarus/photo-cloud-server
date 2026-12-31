package ru.tbcarus.photocloudserver.config;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.classic.spi.ThrowableProxyUtil;
import ch.qos.logback.core.read.ListAppender;
import jakarta.mail.*;
import jakarta.mail.internet.MimeMessage;
import jakarta.mail.internet.MimeUtility;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.slf4j.LoggerFactory;
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.mail.javamail.JavaMailSenderImpl;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;
import ru.tbcarus.photocloudserver.exception.EmailSendException;
import ru.tbcarus.photocloudserver.exception.GlobalExceptionHandler;
import ru.tbcarus.photocloudserver.model.EmailRequest;
import ru.tbcarus.photocloudserver.model.EmailRequestType;
import ru.tbcarus.photocloudserver.model.User;
import ru.tbcarus.photocloudserver.service.EmailService;

import javax.net.ssl.*;
import java.io.*;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.util.Base64;
import java.util.Properties;
import java.util.concurrent.*;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.*;

@ExtendWith(OutputCaptureExtension.class)
@Timeout(30)
class MailPrivacyTest {
    // Синтетический адрес получателя.
    private static final String RECIPIENT = "recipient-p04@example.invalid";
    // Синтетический адрес отправителя.
    private static final String SENDER = "sender-p04@example.invalid";
    // Учётная запись только локального стенда.
    private static final String LOGIN = "smtp-p04-login";
    // Контрольный пароль только локального стенда.
    private static final String PASSWORD = "smtp-p04-password";
    // Контрольный код обеих ссылок.
    private static final String CODE = "p04-code-728194";
    // Контрольное имя в теле письма.
    private static final String NAME = "Получатель П04";
    // Временное хранилище не попадает в репозиторий.
    @TempDir
    static Path directory;
    // Контекст доверяет только сертификату стенда.
    private static SSLContext tls;

    @BeforeAll
    static void certificate() throws Exception {
        // Сертификат с SAN для loopback.
        Path store = directory.resolve("smtp.p12");
        // Вывод keytool отделён от каналов приложения.
        Process process = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "keytool").toString(),
                "-genkeypair", "-alias", "smtp", "-keyalg", "RSA", "-storetype", "PKCS12",
                "-keystore", store.toString(), "-storepass", PASSWORD, "-keypass", PASSWORD,
                "-dname", "CN=localhost", "-ext", "SAN=ip:127.0.0.1,dns:localhost", "-validity", "2", "-noprompt")
                .redirectErrorStream(true).redirectOutput(directory.resolve("keytool.log").toFile()).start();
        assertThat(process.waitFor(20, TimeUnit.SECONDS)).isTrue();
        assertThat(process.exitValue()).isZero();
        // Ключ и единственный доверенный сертификат.
        KeyStore keys = KeyStore.getInstance("PKCS12");
        try (InputStream input = Files.newInputStream(store)) { // Поток хранилища.
            keys.load(input, PASSWORD.toCharArray());
        }
        // Стандартный менеджер ключей сервера.
        KeyManagerFactory km = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        km.init(keys, PASSWORD.toCharArray());
        // Стандартная проверка доверия, без trust-all.
        TrustManagerFactory tm = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        tm.init(keys);
        tls = SSLContext.getInstance("TLS");
        tls.init(km.getKeyManagers(), tm.getTrustManagers(), null);
    }

    @ParameterizedTest
    @EnumSource(EmailRequestType.class)
    void successfulDeliveryIsPrivate(EmailRequestType type, CapturedOutput output) throws Exception {
        exercise(type, false, output);
    }

    @ParameterizedTest
    @EnumSource(EmailRequestType.class)
    void rejectedDeliveryIsPrivate(EmailRequestType type, CapturedOutput output) throws Exception {
        exercise(type, true, output);
    }

    private void exercise(EmailRequestType type, boolean reject, CapturedOutput output) throws Exception {
        // Штатные appenders остаются включёнными.
        Logger root = (Logger) LoggerFactory.getLogger(Logger.ROOT_LOGGER_NAME);
        // Перехватываем также поле исключения каждого события.
        ListAppender<ILoggingEvent> logs = new ListAppender<>();
        logs.start();
        root.addAppender(logs);
        try (SmtpServer server = new SmtpServer(reject)) { // Стенд без вывода в каналы приложения.
            new ApplicationContextRunner().withInitializer(new ConfigDataApplicationContextInitializer())
                    .withUserConfiguration(MailConfig.class, EmailService.class)
                    .withPropertyValues("SMTP_USERNAME=" + LOGIN, "SMTP_PASSWORD=" + PASSWORD,
                            "spring.mail.host=127.0.0.1", "spring.mail.port=" + server.port(),
                            "spring.mail.mail-from=" + SENDER)
                    .run(context -> {
                        // Фактический отправитель приложения; добавлено только доверие к сертификату стенда.
                        JavaMailSenderImpl sender = context.getBean(JavaMailSenderImpl.class);
                        sender.getJavaMailProperties().put("mail.smtp.ssl.socketFactory", tls.getSocketFactory());
                        sender.getJavaMailProperties().put("mail.smtp.ssl.checkserveridentity", "true");
                        // Фиксированный EHLO исключает зависимость стенда от DNS рабочего компьютера.
                        sender.getJavaMailProperties().put("mail.smtp.localhost", "localhost");
                        // Генерация Message-ID также не должна разрешать имя рабочего компьютера через DNS.
                        sender.getJavaMailProperties().put("mail.from", SENDER);
                        assertThat(sender.getSession().getDebug()).isFalse();
                        assertThat(sender.getJavaMailProperties().getProperty("mail.smtp.ssl.enable")).isEqualTo("true");
                        assertThat(sender.getJavaMailProperties().getProperty("mail.smtp.auth")).isEqualTo("true");
                        // Синтетический HTTP-контекст действующего построителя ссылок.
                        MockHttpServletRequest request = new MockHttpServletRequest();
                        request.setScheme("https");
                        request.setServerName("p04.example.invalid");
                        request.setServerPort(443);
                        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));
                        try {
                            // Оба типа проходят настоящий EmailService и шаблоны.
                            EmailRequest email = EmailRequest.builder().type(type).code(CODE)
                                    .user(User.builder().id(904L).email(RECIPIENT).displayName(NAME).build()).build();
                            if (reject) {
                                // Тип ошибки и штатный HTTP-статус сохраняются.
                                EmailSendException failure = catchThrowableOfType(EmailSendException.class,
                                        () -> context.getBean(EmailService.class).sendEmail(email));
                                assertThat(failure).isNotNull();
                                assertThat(failure.getCause().getMessage()).contains("550 rejected");
                                assertThat(failure.getType()).isEqualTo(type);
                                assertThat(new GlobalExceptionHandler().handleEmailSend(failure).getStatusCode().value()).isEqualTo(503);
                            } else {
                                context.getBean(EmailService.class).sendEmail(email);
                            }
                        } finally {
                            RequestContextHolder.resetRequestAttributes();
                        }
                    });
            // MIME разбирается после получения на стенде.
            MimeMessage received = server.message.get(10, TimeUnit.SECONDS);
            assertThat(received.getAllRecipients()).hasSize(1);
            assertThat(received.getAllRecipients()[0].toString()).isEqualTo(RECIPIENT);
            assertThat(received.getFrom()[0].toString()).isEqualTo(SENDER);
            assertThat(received.getSubject()).isEqualTo(type.getTitle());
            // Независимое ожидаемое значение проверяет маршрут и код.
            String link = "https://p04.example.invalid/api/v1/auth/"
                    + (type == EmailRequestType.ACTIVATE ? "register/confirm" : "password/reset/page") + "?code=" + CODE;
            // Декодированное HTML-тело.
            String body = html(received);
            assertThat(body).contains(NAME, link, type == EmailRequestType.ACTIVATE
                    ? "Для активации аккаунта" : "Для смены пароля");
            if (type == EmailRequestType.ACTIVATE) { assertThat(body).contains("href=\"" + link + "\""); }
            // formattedMessage не содержит стек: проверяем его отдельно вместе с сообщениями.
            String journal = logs.list.stream().map(event -> event.getFormattedMessage()
                    + (event.getThrowableProxy() == null ? "" : ThrowableProxyUtil.asString(event.getThrowableProxy())))
                    .collect(Collectors.joining("\n"));
            assertPrivate(output.getOut(), body, link, received);
            assertPrivate(output.getErr(), body, link, received);
            assertPrivate(journal, body, link, received);
            assertThat(journal).contains("Sending " + type + " email to user 904");
            if (reject) { assertThat(journal).contains(type + " email for user 904 was not sent"); }
        } finally {
            root.detachAppender(logs);
            logs.stop();
        }
    }

    private static void assertPrivate(String output, String body, String link, MimeMessage message) throws Exception {
        assertThat(output).doesNotContain("DEBUG SMTP", "DEBUG: Jakarta Mail", "EHLO", "AUTH LOGIN", "AUTH PLAIN",
                "MAIL FROM:", "RCPT TO:", "Content-Type:", "Subject:", "550 ", "smtp://", "smtps://");
        // Открытые значения, base64 и оба MIME-кодирования заголовков.
        for (String secret : new String[]{RECIPIENT, SENDER, LOGIN, PASSWORD, CODE, NAME, link, body, message.getSubject()}) {
            assertThat(output).doesNotContain(secret,
                    Base64.getEncoder().encodeToString(secret.getBytes(StandardCharsets.UTF_8)),
                    MimeUtility.encodeText(secret, "UTF-8", "B"), MimeUtility.encodeText(secret, "UTF-8", "Q"));
        }
        // Реальные строки MIME ловят переносы и quoted-printable кодирование.
        ByteArrayOutputStream wire = new ByteArrayOutputStream();
        message.writeTo(wire);
        for (String line : wire.toString(StandardCharsets.UTF_8).split("\\r?\\n")) { // Строка MIME стенда.
            if (line.length() > 25) { assertThat(output).doesNotContain(line); }
        }
    }

    private static String html(Part part) throws Exception {
        if (part.isMimeType("text/html")) { return (String) part.getContent(); }
        if (part.getContent() instanceof Multipart multipart) { // MIME-контейнер.
            for (int i = 0; i < multipart.getCount(); i++) { // Индекс MIME-части.
                // HTML внутри mixed/related контейнеров.
                String body = html(multipart.getBodyPart(i));
                if (!body.isEmpty()) { return body; }
            }
        }
        return "";
    }

    private static class SmtpServer implements AutoCloseable {
        // Сокет доступен только на loopback.
        private final SSLServerSocket socket;
        // Поток стенда не использует журналы приложения.
        private final ExecutorService worker = Executors.newSingleThreadExecutor();
        // Полученное письмо или первичная ошибка стенда.
        private final Future<MimeMessage> message;

        SmtpServer(boolean reject) throws Exception {
            socket = (SSLServerSocket) tls.getServerSocketFactory().createServerSocket(0, 1, InetAddress.getByName("127.0.0.1"));
            socket.setSoTimeout(10000);
            message = worker.submit(() -> serve(reject));
        }

        int port() { return socket.getLocalPort(); }

        private MimeMessage serve(boolean reject) throws Exception {
            try (SSLSocket client = (SSLSocket) socket.accept()) { // Единственное соединение с отправителем.
                client.setSoTimeout(10000);
                // Протокол остаётся в памяти, не смешивается с выводом приложения.
                BufferedReader input = new BufferedReader(new InputStreamReader(client.getInputStream(), StandardCharsets.US_ASCII));
                // Ответы передаются только клиенту через TLS.
                BufferedWriter output = new BufferedWriter(new OutputStreamWriter(client.getOutputStream(), StandardCharsets.US_ASCII));
                reply(output, "220 localhost test SMTP");
                // MIME сохраняется также при отказе после DATA.
                MimeMessage received = null;
                // Текущая команда клиента.
                String line;
                while ((line = input.readLine()) != null) {
                    if (line.startsWith("EHLO")) { reply(output, "250-localhost\r\n250 AUTH LOGIN"); }
                    else if (line.equals("AUTH LOGIN")) {
                        reply(output, "334 VXNlcm5hbWU6");
                        assertThat(input.readLine()).isEqualTo(Base64.getEncoder().encodeToString(LOGIN.getBytes(StandardCharsets.UTF_8)));
                        reply(output, "334 UGFzc3dvcmQ6");
                        assertThat(input.readLine()).isEqualTo(Base64.getEncoder().encodeToString(PASSWORD.getBytes(StandardCharsets.UTF_8)));
                        reply(output, "235 authenticated");
                    } else if (line.startsWith("MAIL FROM:")) {
                        assertThat(line).contains(SENDER);
                        reply(output, "250 sender accepted");
                    } else if (line.startsWith("RCPT TO:")) {
                        assertThat(line).contains(RECIPIENT);
                        reply(output, "250 recipient accepted");
                    } else if (line.equals("DATA")) {
                        reply(output, "354 send message");
                        // Исходный MIME с восстановленным dot-stuffing.
                        StringBuilder data = new StringBuilder();
                        while ((line = input.readLine()) != null && !line.equals(".")) {
                            data.append(line.startsWith("..") ? line.substring(1) : line).append("\r\n");
                        }
                        received = new MimeMessage(Session.getInstance(new Properties()),
                                new ByteArrayInputStream(data.toString().getBytes(StandardCharsets.US_ASCII)));
                        // Маркеры в ответе обнаруживают утечку через стек исключения.
                        reply(output, reject ? "550 rejected " + RECIPIENT + " " + CODE + " " + PASSWORD : "250 queued");
                    } else if (line.equals("RSET")) { reply(output, "250 reset"); }
                    else if (line.equals("QUIT")) { break; }
                    else { throw new IOException("Unexpected SMTP command on test server"); }
                }
                assertThat(received).isNotNull();
                return received;
            }
        }

        private static void reply(BufferedWriter output, String text) throws IOException {
            output.write(text + "\r\n");
            output.flush();
        }

        @Override
        public void close() throws IOException {
            socket.close();
            worker.shutdownNow();
        }
    }
}
