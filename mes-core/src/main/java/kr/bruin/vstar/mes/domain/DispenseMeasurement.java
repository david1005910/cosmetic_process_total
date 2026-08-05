package kr.bruin.vstar.mes.domain;

import lombok.Data;
import lombok.NoArgsConstructor;
import lombok.AllArgsConstructor;
import javax.persistence.*;
import java.time.Instant;

@Entity
@Table(name = "dispense_measurement", 
       indexes = {
           @Index(name = "idx_dispense_unit", columnList = "unit_id"),
           @Index(name = "idx_dispense_channel", columnList = "channel, measured_at DESC")
       })
@Data
@NoArgsConstructor
@AllArgsConstructor
public class DispenseMeasurement {
    
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;
    
    @Column(name = "unit_id", nullable = false, length = 50)
    private String unitId;
    
    @Column(name = "channel", nullable = false)
    private Integer channel;
    
    @Column(name = "station", length = 10)
    private String station = "ST05";
    
    @Column(name = "target_ml", nullable = false, precision = 5, scale = 2)
    private Double targetMl;
    
    @Column(name = "pump_ml", precision = 5, scale = 2)
    private Double pumpMl;
    
    @Column(name = "vision_ml", precision = 5, scale = 2)
    private Double visionMl;
    
    @Column(name = "entry_timestamp")
    private Instant entryTimestamp;
    
    @Column(name = "plasma_to_dispense_ms")
    private Integer plasmaToDispenseMs;
    
    @Column(name = "wettability_angle_deg", precision = 5, scale = 2)
    private Double wettabilityAngleDeg;
    
    @Column(name = "wettability_risk_flag")
    private Boolean wettabilityRiskFlag = false;
    
    @Column(name = "temperature_c", precision = 5, scale = 2)
    private Double temperatureC;
    
    @Column(name = "measured_at", nullable = false)
    private Instant measuredAt;
    
    @PrePersist
    protected void onCreate() {
        if (measuredAt == null) {
            measuredAt = Instant.now();
        }
        if (targetMl == null) {
            targetMl = 10.0; // Default target
        }
    }
    
    public Double getPumpVisionGap() {
        if (pumpMl != null && visionMl != null) {
            return Math.abs(pumpMl - visionMl);
        }
        return null;
    }
    
    public Double getPumpError() {
        if (pumpMl != null && targetMl != null) {
            return pumpMl - targetMl;
        }
        return null;
    }
    
    public boolean isOutOfSpec() {
        Double error = getPumpError();
        return error != null && Math.abs(error) > 0.5; // 0.5 mL tolerance
    }
}