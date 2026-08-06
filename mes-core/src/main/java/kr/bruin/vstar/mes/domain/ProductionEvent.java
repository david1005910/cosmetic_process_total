package kr.bruin.vstar.mes.domain;

import lombok.Data;
import lombok.NoArgsConstructor;
import lombok.AllArgsConstructor;
import jakarta.persistence.*;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;

/**
 * Downtime and other production events — the denominator side of the SAT
 * calculation.
 *
 * `category` decides whether an event is subtracted from available time. Which
 * categories qualify is contractual, not a code constant, so it arrives from
 * SatProperties rather than being hardcoded here (Constitution VIII).
 */
@Entity
@Table(name = "production_event", indexes = {
    @Index(name = "idx_event_time", columnList = "started_at DESC"),
    @Index(name = "idx_event_type", columnList = "event_type")
})
@Data
@NoArgsConstructor
@AllArgsConstructor
public class ProductionEvent {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "event_type", nullable = false, length = 30)
    private String eventType;

    @Column(name = "category", length = 30)
    private String category;

    @Column(name = "started_at", nullable = false)
    private Instant startedAt;

    @Column(name = "ended_at")
    private Instant endedAt;

    @Column(name = "duration_seconds")
    private Integer durationSeconds;

    @Column(name = "station", length = 10)
    private String station;

    @Column(name = "reason", length = 200)
    private String reason;

    @Column(name = "operator_comment", columnDefinition = "text")
    private String operatorComment;

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "metadata", columnDefinition = "jsonb")
    private Map<String, Object> metadata = new HashMap<>();

    @PrePersist
    protected void onCreate() {
        if (durationSeconds == null && startedAt != null && endedAt != null) {
            durationSeconds = (int) Duration.between(startedAt, endedAt).getSeconds();
        }
    }

    /**
     * Duration in seconds, never null.
     *
     * SAT sums this across events; an open-ended event (ended_at still null)
     * contributes zero rather than blowing up the whole evaluation.
     */
    public long durationSecondsOrZero() {
        return durationSeconds == null ? 0L : durationSeconds;
    }

    public boolean isOpen() {
        return endedAt == null;
    }
}
