package ru.tbcarus.photocloudserver.service.upload;

import org.springframework.stereotype.Component;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

// Один процесс Server: занятые UUID не образуют очередь медленных сетевых запросов.
@Component
public class UploadSessionLocks {
    private final Map<UUID, Boolean> busy = new HashMap<>();
    private final Map<UUID, Runnable> available = new HashMap<>();

    public synchronized boolean acquire(UUID id) { return busy.putIfAbsent(id, Boolean.TRUE) == null; }
    public synchronized boolean acquireOrNotify(UUID id, Runnable signal) {
        if (acquire(id)) return true;
        available.put(id, signal);
        return false;
    }

    public void release(UUID id) {
        Runnable signal;
        synchronized (this) {
            busy.remove(id);
            signal = available.remove(id);
        }
        if (signal != null) signal.run();
    }
}
