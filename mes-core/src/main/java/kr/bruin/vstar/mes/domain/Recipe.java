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

/**
 * Process recipe, versioned rather than mutated.
 *
 * The schema installs DO INSTEAD NOTHING rules for UPDATE and DELETE on this
 * table (Constitution III), so a parameter change means issuing a new version,
 * not editing this row. Any setter call after persist is silently a no-op at
 * the database — that is intentional, and AC-7 verifies it.
 */
@Entity
@Table(name = "recipe", uniqueConstraints = {
    @UniqueConstraint(name = "recipe_recipe_code_version_key", columnNames = {"recipe_code", "version"})
})
@Data
@NoArgsConstructor
@AllArgsConstructor
public class Recipe {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "recipe_code", nullable = false, length = 50)
    private String recipeCode;

    @Column(name = "version", nullable = false)
    private Integer version;

    /** DRAFT, APPROVED or OBSOLETE — enforced by a CHECK constraint. */
    @Column(name = "status", nullable = false, length = 20)
    private String status = "DRAFT";

    @Column(name = "target_volume_ml", nullable = false)
    private Double targetVolumeMl;

    @Column(name = "plasma_power_w")
    private Integer plasmaPowerW;

    @Column(name = "plasma_duration_ms")
    private Integer plasmaDurationMs;

    @Column(name = "dispense_speed_ml_s")
    private Double dispenseSpeedMlS;

    @Column(name = "cap_torque_nm")
    private Double capTorqueNm;

    @Column(name = "tact_time_ms")
    private Integer tactTimeMs = 5400;

    /**
     * Elapsed-time ceiling from ST04 exit to ST05 entry.
     *
     * This is the second, independent leg of the wettability suspect rule: a
     * unit trips the flag if the physics model says the contact angle recovered
     * past threshold OR if it simply sat too long. The time condition is the
     * safety net that still fires when the model is not trusted, so it must not
     * be collapsed into the model check.
     */
    @Column(name = "max_plasma_to_dispense_ms")
    private Integer maxPlasmaToDispenseMs = 180000;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    @Column(name = "approved_at")
    private Instant approvedAt;

    @Column(name = "approved_by", length = 100)
    private String approvedBy;

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "metadata", columnDefinition = "jsonb")
    private Map<String, Object> metadata = new HashMap<>();

    @PrePersist
    protected void onCreate() {
        if (createdAt == null) {
            createdAt = Instant.now();
        }
    }

    public boolean isApproved() {
        return "APPROVED".equals(status);
    }
}
