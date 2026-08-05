package kr.bruin.vstar.edge;

import com.fasterxml.jackson.databind.ObjectMapper;
import kr.bruin.vstar.edge.OpcUaCollector.TagSample;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.*;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;

/**
 * 로컬 스필 버퍼.
 *
 * 원칙 II(설비 가용성 우선)의 물리적 구현이다. Kafka가 죽어도, DB가 죽어도,
 * MES 전체가 죽어도 설비는 계속 돈다. 그동안의 계측을 여기에 흘려두고
 * 복구되면 밀어 넣는다.
 *
 * 형식: JSON Lines. 파일당 최대 64MB, 롤링.
 * 순서: 파일명에 생성 시각을 넣어 오래된 것부터 drain한다.
 *
 * 용량 초과 시 가장 오래된 파일부터 폐기한다. 무한정 쌓다가 디스크를 채워
 * 설비 PC를 멈추게 하는 것이 더 나쁘다. 폐기 시에는 WARN이 아니라 ERROR로
 * 남긴다 — 계측 손실은 조용히 지나가면 안 되는 사건이다.
 */
@Component
public class LocalSpillBuffer {

    private static final Logger log = LoggerFactory.getLogger(LocalSpillBuffer.class);
    private static final long ROLL_BYTES = 64L * 1024 * 1024;

    private final Path dir;
    private final long maxBytes;
    private final ObjectMapper mapper = new ObjectMapper();
    private final ReentrantLock lock = new ReentrantLock();

    private BufferedWriter writer;
    private Path currentFile;
    private long currentBytes;

    public LocalSpillBuffer(EdgeProperties props) throws IOException {
        this.dir = Paths.get(props.spill().dir());
        this.maxBytes = props.spill().maxBytes();
        Files.createDirectories(dir);
        roll();
        long pending = pendingBytes();
        if (pending > 0) {
            log.warn("이전 세션의 미전송 계측 {} MB 발견 — 복구 시 자동 전송",
                    pending / 1024 / 1024);
        }
    }

    // ───────────────────────── 쓰기 ─────────────────────────

    public void write(TagSample s) {
        lock.lock();
        try {
            String line = mapper.writeValueAsString(Map.of(
                    "key", s.key(),
                    "station", s.station() == null ? "" : s.station(),
                    "value", s.value() == null ? "" : s.value(),
                    "rawValue", s.rawValue() == null ? "" : s.rawValue(),
                    "ts", s.timestampMs(),
                    "unitId", s.unitId() == null ? "" : s.unitId()
            ));
            writer.write(line);
            writer.newLine();
            currentBytes += line.length() + 1;

            if (currentBytes >= ROLL_BYTES) {
                roll();
                enforceQuota();
            }
        } catch (IOException e) {
            log.error("스필 쓰기 실패 — 계측 손실 발생 tag={}", s.key(), e);
        } finally {
            lock.unlock();
        }
    }

    /** 주기적 flush. 전원 차단 시 손실 구간을 줄인다. */
    public void flush() {
        lock.lock();
        try {
            if (writer != null) writer.flush();
        } catch (IOException e) {
            log.warn("스필 flush 실패", e);
        } finally {
            lock.unlock();
        }
    }

    // ───────────────────────── 배출 ─────────────────────────

    /**
     * 오래된 파일부터 재전송한다.
     *
     * 한 파일 안에서 전송 중 실패하면 그 파일은 남겨두고 중단한다.
     * 부분 성공을 추적하려면 오프셋 파일이 필요한데, 중복 전송이
     * MES Core의 멱등성 제약(unit_id, station 유니크)으로 무해하므로
     * 파일 단위 재시도가 더 단순하고 안전하다.
     */
    public int drain(Consumer<TagSample> sink) {
        List<Path> files = closedFiles();
        int sent = 0;

        for (Path f : files) {
            int fileSent = 0;
            try (BufferedReader r = Files.newBufferedReader(f, StandardCharsets.UTF_8)) {
                String line;
                while ((line = r.readLine()) != null) {
                    if (line.isBlank()) continue;
                    sink.accept(parse(line));
                    fileSent++;
                }
            } catch (Exception e) {
                log.warn("스필 재전송 중단 file={} sent={} — 다음 주기 재시도",
                        f.getFileName(), fileSent);
                return sent;
            }

            try {
                Files.deleteIfExists(f);
            } catch (IOException e) {
                log.error("스필 파일 삭제 실패 — 중복 전송 가능 file={}", f, e);
            }
            sent += fileSent;
        }

        if (sent > 0) log.info("스필 재전송 완료: {}건", sent);
        return sent;
    }

    public long pendingBytes() {
        try (var s = Files.list(dir)) {
            return s.filter(p -> p.toString().endsWith(".jsonl"))
                    .mapToLong(p -> {
                        try { return Files.size(p); } catch (IOException e) { return 0; }
                    }).sum();
        } catch (IOException e) {
            return 0;
        }
    }

    // ───────────────────────── 내부 ─────────────────────────

    private void roll() throws IOException {
        if (writer != null) {
            writer.close();
            Files.move(currentFile,
                    dir.resolve(currentFile.getFileName().toString().replace(".open", ".jsonl")),
                    StandardCopyOption.REPLACE_EXISTING);
        }
        currentFile = dir.resolve("spill-" + System.currentTimeMillis() + ".jsonl.open");
        writer = Files.newBufferedWriter(currentFile, StandardCharsets.UTF_8,
                StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        currentBytes = 0;
    }

    private List<Path> closedFiles() {
        try (var s = Files.list(dir)) {
            return s.filter(p -> p.getFileName().toString().endsWith(".jsonl"))
                    .sorted(Comparator.comparing(this::createdAt))
                    .toList();
        } catch (IOException e) {
            return List.of();
        }
    }

    private void enforceQuota() {
        long total = pendingBytes();
        if (total <= maxBytes) return;

        for (Path f : closedFiles()) {
            if (total <= maxBytes) break;
            try {
                long sz = Files.size(f);
                Files.delete(f);
                total -= sz;
                log.error("스필 용량 초과로 계측 폐기: {} ({} MB) — 상위 시스템 복구 필요",
                        f.getFileName(), sz / 1024 / 1024);
            } catch (IOException ignored) {
            }
        }
    }

    private long createdAt(Path p) {
        try {
            return Files.readAttributes(p, BasicFileAttributes.class)
                    .creationTime().toMillis();
        } catch (IOException e) {
            return 0;
        }
    }

    private TagSample parse(String line) throws IOException {
        var m = mapper.readValue(line, Map.class);
        Object v = m.get("value");
        return new TagSample(
                str(m.get("key")), str(m.get("station")),
                (v == null || "".equals(v)) ? null : ((Number) v).doubleValue(),
                str(m.get("rawValue")),
                ((Number) m.get("ts")).longValue(),
                emptyToNull(str(m.get("unitId"))));
    }

    private static String str(Object o) { return o == null ? null : o.toString(); }
    private static String emptyToNull(String s) { return s == null || s.isEmpty() ? null : s; }
}
