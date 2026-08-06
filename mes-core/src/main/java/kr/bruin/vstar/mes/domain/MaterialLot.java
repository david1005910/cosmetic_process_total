package kr.bruin.vstar.mes.domain;

import lombok.Data;
import lombok.NoArgsConstructor;
import lombok.AllArgsConstructor;
import jakarta.persistence.*;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;
import java.time.Instant;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.Map;

@Entity
@Table(name = "material_lot", indexes = {
    @Index(name = "idx_material_lot_type", columnList = "type"),
    @Index(name = "idx_material_lot_received", columnList = "received_at DESC")
})
@Data
@NoArgsConstructor
@AllArgsConstructor
public class MaterialLot {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "lot_no", unique = true, nullable = false, length = 50)
    private String lotNo;

    /** BODY, VESSEL, CAP or SOLUTION — enforced by a CHECK constraint in the schema. */
    @Column(name = "type", nullable = false, length = 20)
    private String type;

    @Column(name = "supplier", length = 100)
    private String supplier;

    @Column(name = "received_at", nullable = false)
    private Instant receivedAt;

    @Column(name = "expiry_date")
    private LocalDate expiryDate;

    @Column(name = "quantity_received")
    private Integer quantityReceived;

    @Column(name = "quantity_used")
    private Integer quantityUsed = 0;

    @Column(name = "quality_status", length = 20)
    private String qualityStatus = "PASSED";

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "metadata", columnDefinition = "jsonb")
    private Map<String, Object> metadata = new HashMap<>();

    @PrePersist
    protected void onCreate() {
        if (receivedAt == null) {
            receivedAt = Instant.now();
        }
    }

    public MaterialType materialType() {
        return MaterialType.from(type);
    }

    public boolean isConsumable() {
        return "PASSED".equals(qualityStatus);
    }
}
