package kr.bruin.vstar.mes.domain;

import lombok.Data;
import lombok.NoArgsConstructor;
import lombok.AllArgsConstructor;
import jakarta.persistence.*;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

/**
 * An immutable SAT judgment snapshot.
 *
 * Two properties make this table contractually usable, and both are enforced
 * below the application:
 *
 *   1. Immutability — the schema installs DO INSTEAD NOTHING rules for UPDATE
 *      and DELETE (Constitution III). A re-evaluation appends a new row.
 *   2. Self-description — every input that shaped the verdict is stored on the
 *      row itself: the threshold, which metric it was applied to, the warm-up
 *      exclusion, the excluded downtime categories, and both numerator and
 *      denominator for each rate. Constitution VIII exists so that "how did you
 *      arrive at that number" is answerable on the SAT floor, months later,
 *      without access to the configuration that was live at the time.
 */
@Entity
@Table(name = "sat_evaluation")
@Data
@NoArgsConstructor
@AllArgsConstructor
public class SatEvaluation {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "evaluation_id")
    private UUID evaluationId;

    @Column(name = "period_from", nullable = false)
    private Instant periodFrom;

    @Column(name = "period_to", nullable = false)
    private Instant periodTo;

    // --- configuration snapshot: what the verdict was measured against ---

    @Column(name = "threshold_pct", nullable = false)
    private Double thresholdPct;

    /** AVAILABILITY, QUALITY or OEE — undecided contractually (NC-2), so it is recorded per judgment. */
    @Column(name = "applies_to", nullable = false, length = 20)
    private String appliesTo;

    @Column(name = "warmup_excluded_minutes")
    private Integer warmupExcludedMinutes;

    @Column(name = "exclude_categories", columnDefinition = "text[]")
    private String[] excludeCategories;

    // --- numerators and denominators: shown, not just the resulting rates ---

    @Column(name = "total_time_seconds", nullable = false)
    private Integer totalTimeSeconds;

    @Column(name = "available_time_seconds", nullable = false)
    private Integer availableTimeSeconds;

    @Column(name = "performance_time_seconds", nullable = false)
    private Integer performanceTimeSeconds;

    @Column(name = "quality_units_produced", nullable = false)
    private Integer qualityUnitsProduced;

    @Column(name = "total_units_produced", nullable = false)
    private Integer totalUnitsProduced;

    // --- computed rates ---

    @Column(name = "availability_pct")
    private Double availabilityPct;

    @Column(name = "performance_pct")
    private Double performancePct;

    @Column(name = "quality_pct")
    private Double qualityPct;

    @Column(name = "oee_pct")
    private Double oeePct;

    /** PASS or FAIL — enforced by a CHECK constraint. */
    @Column(name = "result", nullable = false, length = 10)
    private String result;

    @Column(name = "evaluated_at", nullable = false)
    private Instant evaluatedAt;

    @Column(name = "evaluated_by", length = 100)
    private String evaluatedBy;

    @Column(name = "report_url", columnDefinition = "text")
    private String reportUrl;

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "metadata", columnDefinition = "jsonb")
    private Map<String, Object> metadata = new HashMap<>();

    @PrePersist
    protected void onCreate() {
        if (evaluatedAt == null) {
            evaluatedAt = Instant.now();
        }
        if (evaluationId == null) {
            evaluationId = UUID.randomUUID();
        }
    }

    public boolean isPassed() {
        return "PASS".equals(result);
    }
}
