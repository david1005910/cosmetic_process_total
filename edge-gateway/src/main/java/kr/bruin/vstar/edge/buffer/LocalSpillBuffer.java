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
    
    public List<Map<String, Object>> drain(int limit) {
        List<Map<String, Object>> result = new ArrayList<>();
        
        try {
            Path spillPath = Paths.get(spillDir);
            if (!Files.exists(spillPath)) {
                return result;
            }
            
            try (DirectoryStream<Path> stream = Files.newDirectoryStream(spillPath, "spill_*.json")) {
                int count = 0;
                List<Path> processedFiles = new ArrayList<>();
                
                for (Path file : stream) {
                    if (count >= limit) break;
                    
                    try {
                        Map<String, Object> data = objectMapper.readValue(file.toFile(), Map.class);
                        result.add(data);
                        processedFiles.add(file);
                        count++;
                    } catch (IOException e) {
                        log.warn("Failed to read spill file: {}", file, e);
                        Files.deleteIfExists(file);
                    }
                }
                
                for (Path file : processedFiles) {
                    Files.deleteIfExists(file);
                }
                
                if (result.size() > 0) {
                    log.info("Drained {} records from spill buffer", result.size());
                }
                
            }
        } catch (IOException e) {
            log.error("Failed to drain spill buffer", e);
        }
        
        return result;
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