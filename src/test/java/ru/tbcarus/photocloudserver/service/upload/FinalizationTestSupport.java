package ru.tbcarus.photocloudserver.service.upload;

import org.springframework.test.util.ReflectionTestUtils;
import java.time.Duration;
import static org.awaitility.Awaitility.await;
import static org.mockito.Mockito.*;

public final class FinalizationTestSupport {
    private FinalizationTestSupport() {}
    public static void suppressSignals(UploadSessionService spy) { doNothing().when(spy).submitFinalization(); }
    public static void restoreSignals(UploadSessionService spy) { doCallRealMethod().when(spy).submitFinalization(); }
    public static void signal(UploadSessionService service) { service.submitFinalization(); }
    public static void awaitIdle(UploadSessionService service) {
        UploadFinalizationQueue queue = (UploadFinalizationQueue) ReflectionTestUtils.getField(service, "finalizations");
        await().atMost(Duration.ofSeconds(60)).until(queue::idle);
    }
}
