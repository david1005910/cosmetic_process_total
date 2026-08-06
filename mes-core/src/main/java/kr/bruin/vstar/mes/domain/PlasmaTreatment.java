package kr.bruin.vstar.mes.domain;

import lombok.Data;
import lombok.NoArgsConstructor;
import lombok.AllArgsConstructor;
import jakarta.persistence.*;
import java.time.Instant;

@Entity
@Table(name = "plasma_treatment")
@Data
@NoArgsConstructor
@AllArgsConstructor
public class PlasmaTreatment {
    
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;
    
    @Column(name = "unit_id", nullable = false, length = 50)
    private String unitId;
    
    @Column(name = "station", length = 10)
    private String station = "ST04";
    
    @Column(name = "power_w", nullable = false)
    private Integer powerW;
    
    @Column(name = "duration_ms", nullable = false)
    private Integer durationMs;
    
    @Column(name = "dose_computed")
    private Double doseComputed;
    
    @Column(name = "exit_timestamp")
    private Instant exitTimestamp;
    
    @Column(name = "measured_at", nullable = false)
    private Instant measuredAt;
    
    @PrePersist
    protected void onCreate() {
        if (measuredAt == null) {
            measuredAt = Instant.now();
        }
        if (doseComputed == null && powerW != null && durationMs != null) {
            doseComputed = powerW * durationMs / 1000.0;
        }
    }
    
    public double calculateDose() {
        return powerW * durationMs / 1000.0;
    }
}