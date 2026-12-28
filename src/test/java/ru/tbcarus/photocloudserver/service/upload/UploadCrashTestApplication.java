package ru.tbcarus.photocloudserver.service.upload;

import org.springframework.boot.SpringApplication;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.context.annotation.Bean;
import org.springframework.core.env.Environment;
import ru.tbcarus.photocloudserver.PhotoCloudServerApplication;
import java.nio.file.*;
import java.util.concurrent.CountDownLatch;
import static org.mockito.Mockito.*;

// Только дочерние тестовые JVM: управляемое окно после COMMIT перед отправкой сигнала.
public class UploadCrashTestApplication {
    public static void main(String[] args) {
        SpringApplication.run(new Class<?>[]{PhotoCloudServerApplication.class, Faults.class}, args);
    }
    // Регистрируется только явно из main; component scan других smoke-тестов не должен её видеть.
    static class Faults {
        @Bean static BeanPostProcessor signalBarrier(Environment environment) {
            return new BeanPostProcessor() {
                @Override public Object postProcessAfterInitialization(Object bean, String name) {
                    if (!(bean instanceof UploadSessionService service)) return bean;
                    UploadSessionService spy = spy(service);
                    doAnswer(call -> {
                        String marker = environment.getProperty("test.signal-barrier");
                        if (marker != null && Files.exists(Path.of(marker + ".armed"))) {
                            Files.writeString(Path.of(marker + ".committed"), "COMMIT reached; signal not sent");
                            new CountDownLatch(1).await();
                        }
                        if (environment.getProperty("test.suppress-signals", Boolean.class, false)) return null;
                        return call.callRealMethod();
                    }).when(spy).submitFinalization();
                    return spy;
                }
            };
        }
    }
}
