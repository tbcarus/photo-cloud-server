package ru.tbcarus.photocloudserver.service;

import jakarta.mail.MessagingException;
import jakarta.mail.internet.MimeMessage;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.mail.MailException;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.mail.javamail.MimeMessageHelper;
import org.springframework.stereotype.Service;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;
import org.thymeleaf.context.Context;
import org.thymeleaf.exceptions.TemplateEngineException;
import org.thymeleaf.spring6.SpringTemplateEngine;
import ru.tbcarus.photocloudserver.controller.PasswordController;
import ru.tbcarus.photocloudserver.controller.RegisterController;
import ru.tbcarus.photocloudserver.exception.EmailSendException;
import ru.tbcarus.photocloudserver.model.EmailContext;
import ru.tbcarus.photocloudserver.model.EmailRequest;
import ru.tbcarus.photocloudserver.model.EmailRequestType;

import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;

@Service
@RequiredArgsConstructor
@Slf4j
public class EmailService {
    // Renders email templates and sends registration and password-management emails.

    private final JavaMailSender mailSender;
    private final SpringTemplateEngine templateEngine;

    @Value("${spring.mail.mail-from}")
    private String mailFrom;

    @Value("${auth.request.activation-valid-days}")
    private int activationValidDays;

    public static final String CONFIRMATION_EMAIL_TEMPLATE = "email/confirmationTemplate";
    public static final String PASSWORD_RESET_EMAIL_TEMPLATE = "email/passwordResetTemplate";

    public void sendEmail(EmailRequest emailRequest) {
        try {
            MimeMessage message = mailSender.createMimeMessage();
            MimeMessageHelper helper = new MimeMessageHelper(message, MimeMessageHelper.MULTIPART_MODE_MIXED_RELATED, StandardCharsets.UTF_8.name());
            Context context = new Context();
            EmailContext email = getEmailContext(emailRequest);

            context.setVariables(email.getContext());
            helper.setFrom(email.getFrom());
            helper.setTo(email.getTo());
            helper.setSubject(email.getSubject());
            String html = templateEngine.process(email.getTemplate(), context);
            helper.setText(html, true);

            // Ссылка в письме содержит код подтверждения: ни письмо, ни контекст шаблона в лог не пишутся.
            log.info("Sending {} email to user {}", emailRequest.getType(), emailRequest.getUser().getId());
            mailSender.send(message);
        } catch (MessagingException | MailException | TemplateEngineException e) {
            // Ошибка формирования или отправки: сохранённые данные не откатываются, клиент получает 503.
            // Ответ SMTP в исключении может содержать адрес и содержимое письма; сохраняем только штатное сообщение.
            log.error("{} email for user {} was not sent", emailRequest.getType(), emailRequest.getUser().getId());
            throw new EmailSendException(emailRequest.getType(), e);
        }
    }

    public EmailContext getEmailContext(EmailRequest emailRequest) {
        EmailContext email = new EmailContext();
        email.setTo(emailRequest.getUser().getEmail());
        email.setSubject(emailRequest.getType().getTitle());
        email.setFromDisplayName("FROM_DISPLAY_NAME");
        email.setDisplayName("DISPLAY_NAME");
        email.setFrom(mailFrom);

        if (EmailRequestType.ACTIVATE.equals(emailRequest.getType())) {
            email.setTemplate(CONFIRMATION_EMAIL_TEMPLATE);
        }
        if (EmailRequestType.PASSWORD_RESET.equals(emailRequest.getType())) {
            email.setTemplate(PASSWORD_RESET_EMAIL_TEMPLATE);
        }

        Map<String, Object> map = new HashMap<>();
        String displayName = emailRequest.getUser().getDisplayName();
        map.put("name", displayName != null ? displayName : emailRequest.getUser().getEmail());
        map.put("emailRequest", emailRequest);
        if (EmailRequestType.ACTIVATE.equals(emailRequest.getType())) {
            map.put("activationValidDays", activationValidDays);
        }
        ServletRequestAttributes servletRequestAttributes = (ServletRequestAttributes) RequestContextHolder.getRequestAttributes();
        HttpServletRequest request = Objects.requireNonNull(servletRequestAttributes).getRequest();
        String targetPath = EmailRequestType.ACTIVATE.equals(emailRequest.getType())
                ? RegisterController.BASE_URL + RegisterController.CONFIRM_URL
                : PasswordController.BASE_URL + PasswordController.RESET_PAGE_URL;

        StringBuilder urlBuilder = new StringBuilder();
        urlBuilder
                .append(request.getScheme()).append("://")
                .append(request.getServerName())
                .append(request.getServerPort() == 80 || request.getServerPort() == 443 ? "" : ":" + request.getServerPort())
                .append(request.getContextPath())
                .append(targetPath)
                .append("?code=").append(emailRequest.getCode());
        String link = urlBuilder.toString();

        map.put("link", link);
        map.put("mailTo", mailFrom);
        email.setContext(map);

        return email;
    }
}
