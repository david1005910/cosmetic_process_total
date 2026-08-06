package kr.bruin.vstar.edge.buffer;

import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Predicate;

@Slf4j
@Component
public class LocalSpillBuffer {
    
    @Value("${spill.dir:/var/spill}")
    private String spillDir;
    
    private final AtomicBoolean offlineMode = new AtomicBoolean(false);
    private final AtomicLong spilledCount = new AtomicLong(0);
    private final ObjectMapper objectMapper = new ObjectMapper();
    
    public synchronized void write(Map<String, Object> data) {
        try {
            Path spillPath = Paths.get(spillDir);
            Files.createDirectories(spillPath);
            
            String fileName = String.format("spill_%d_%s.json", 
                System.currentTimeMillis(), 
                UUID.randomUUID().toString().substring(0, 8));
            
            Path filePath = spillPath.resolve(fileName);
            objectMapper.writeValue(filePath.toFile(), data);
            
            spilledCount.incrementAndGet();
            log.debug("Spilled data to: {}", filePath);
            
        } catch (IOException e) {
            log.error("Failed to write to spill buffer", e);
        }
    }
    
    /**
     * Replays spilled records through {@code republisher}, deleting each file
     * only once its record has been accepted.
     *
     * Delete-after-confirm is the whole point. Reading a record and removing it
     * before knowing whether it landed turns a still-unreachable broker into
     * permanent measurement loss — the failure this buffer exists to prevent.
     * A record that fails to republish stays on disk for the next cycle, and
     * the drain stops there rather than hammering a broker that is evidently
     * still down.
     *
     * Replay order is oldest-first: file names carry their creation millis, so
     * sorting by name restores chronological order that the directory stream
     * does not guarantee.
     *
     * @return how many records were successfully republished
     */
    public int drain(int limit, Predicate<Map<String, Object>> republisher) {
        int republished = 0;

        try {
            Path spillPath = Paths.get(spillDir);
            if (!Files.exists(spillPath)) {
                return 0;
            }

            List<Path> files = new ArrayList<>();
            try (DirectoryStream<Path> stream = Files.newDirectoryStream(spillPath, "spill_*.json")) {
                for (Path file : stream) {
                    files.add(file);
                }
            }
            files.sort(Comparator.comparing(p -> p.getFileName().toString()));

            for (Path file : files) {
                if (republished >= limit) {
                    break;
                }

                Map<String, Object> data;
                try {
                    data = objectMapper.readValue(file.toFile(), Map.class);
                } catch (IOException e) {
                    // Unreadable content cannot be republished and will never
                    // become readable. Log loudly and drop it — measurement loss
                    // is never a debug-level event.
                    log.error("Discarding unreadable spill file {}: {}", file, e.getMessage());
                    Files.deleteIfExists(file);
                    continue;
                }

                boolean accepted;
                try {
                    accepted = republisher.test(data);
                } catch (Exception e) {
                    log.warn("Republish threw for spill file {}: {}", file, e.getMessage());
                    accepted = false;
                }

                if (!accepted) {
                    log.warn("Republish still failing; leaving {} record(s) on disk", files.size() - republished);
                    break;
                }

                Files.deleteIfExists(file);
                republished++;
            }

            if (republished > 0) {
                log.info("Drained {} record(s) from spill buffer", republished);
            }

        } catch (IOException e) {
            log.error("Failed to drain spill buffer", e);
        }

        return republished;
    }
    
    public boolean hasData() {
        try {
            Path spillPath = Paths.get(spillDir);
            if (!Files.exists(spillPath)) {
                return false;
            }
            
            try (DirectoryStream<Path> stream = Files.newDirectoryStream(spillPath, "spill_*.json")) {
                return stream.iterator().hasNext();
            }
        } catch (IOException e) {
            return false;
        }
    }
    
    public void setOfflineMode(boolean offline) {
        this.offlineMode.set(offline);
        log.info("Spill buffer offline mode: {}", offline);
    }
    
    public boolean isOfflineMode() {
        return offlineMode.get();
    }
    
    public long getSpilledCount() {
        return spilledCount.get();
    }
}