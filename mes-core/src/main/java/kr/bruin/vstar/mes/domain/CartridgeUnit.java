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

@Entity
@Table(name = "cartridge_unit")
@Data
@NoArgsConstructor
@AllArgsConstructor
public class CartridgeUnit {
    
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;
    
    @Column(name = "unit_id", unique = true, nullable = false, length = 50)
    private String unitId;
    
    @Column(name = "state", nullable = false, length = 20)
    private String state = "CREATED";
    
    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "body_lot_id")
    private MaterialLot bodyLot;
    
    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "vessel_lot_id")
    private MaterialLot vesselLot;
    
    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "cap_lot_id")
    private MaterialLot capLot;
    
    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "solution_lot_id")
    private MaterialLot solutionLot;
    
    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "recipe_id")
    private Recipe recipe;
    
    @Column(name = "started_at")
    private Instant startedAt;
    
    @Column(name = "completed_at")
    private Instant completedAt;
    
    @Column(name = "blister_pack_id", length = 50)
    private String blisterPackId;
    
    @Column(name = "pocket_index")
    private Integer pocketIndex;
    
    @Column(name = "quality_status", length = 20)
    private String qualityStatus = "PENDING";
    
    @Column(name = "reject_reason", length = 200)
    private String rejectReason;
    
    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "metadata", columnDefinition = "jsonb")
    private Map<String, Object> metadata = new HashMap<>();
    
    @PrePersist
    protected void onCreate() {
        if (startedAt == null) {
            startedAt = Instant.now();
        }
    }
    
    public boolean isCompleted() {
        return "COMPLETED".equals(state) && completedAt != null;
    }
    
    public boolean isPassed() {
        return "PASSED".equals(qualityStatus);
    }
    
    public void transitionTo(String newState) {
        // State machine validation
        if (!isValidTransition(this.state, newState)) {
            throw new IllegalStateException(
                String.format("Invalid transition from %s to %s", this.state, newState));
        }
        this.state = newState;
        
        if ("COMPLETED".equals(newState) && completedAt == null) {
            completedAt = Instant.now();
        }
    }
    
    private boolean isValidTransition(String from, String to) {
        // Define valid state transitions
        Map<String, String[]> validTransitions = Map.of(
            "CREATED", new String[]{"INSERTED", "REJECTED"},
            "INSERTED", new String[]{"PLASMA_TREATED", "REJECTED"},
            "PLASMA_TREATED", new String[]{"DISPENSED", "REJECTED"},
            "DISPENSED", new String[]{"CAPPED", "REJECTED"},
            "CAPPED", new String[]{"COMPLETED", "REJECTED"},
            "REJECTED", new String[]{},
            "COMPLETED", new String[]{}
        );
        
        String[] allowed = validTransitions.get(from);
        if (allowed == null) return false;
        
        for (String s : allowed) {
            if (s.equals(to)) return true;
        }
        return false;
    }
}