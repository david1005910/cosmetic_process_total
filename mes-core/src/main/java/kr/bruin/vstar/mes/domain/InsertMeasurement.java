package kr.bruin.vstar.mes.domain;

import lombok.Data;
import lombok.NoArgsConstructor;
import lombok.AllArgsConstructor;
import jakarta.persistence.*;
import java.time.Instant;

/**
 * ST02 press-fit force measurement, one row per unit.
 *
 * curveData holds the whole force-vs-displacement trace, not just the peak.
 * Shape changes in that curve are what let insertion defects be caught before
 * they show up as a peak-force excursion, so the buffer is stored wholesale.
 */
@Entity
@Table(name = "insert_measurement")
@Data
@NoArgsConstructor
@AllArgsConstructor
public class InsertMeasurement {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "unit_id", nullable = false, length = 50)
    private String unitId;

    @Column(name = "station", length = 10)
    private String station = "ST02";

    @Column(name = "peak_force_n")
    private Double peakForceN;

    @Column(name = "curve_data", columnDefinition = "double precision[]")
    private double[] curveData;

    @Column(name = "anomaly_score")
    private Double anomalyScore;

    @Column(name = "measured_at", nullable = false)
    private Instant measuredAt;

    @PrePersist
    protected void onCreate() {
        if (measuredAt == null) {
            measuredAt = Instant.now();
        }
    }

    public int curveLength() {
        return curveData == null ? 0 : curveData.length;
    }
}
