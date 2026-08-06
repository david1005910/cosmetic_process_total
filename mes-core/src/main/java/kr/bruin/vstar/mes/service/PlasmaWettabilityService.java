package kr.bruin.vstar.mes.service;

import kr.bruin.vstar.mes.domain.DispenseMeasurement;
import kr.bruin.vstar.mes.domain.PlasmaTreatment;
import kr.bruin.vstar.mes.domain.Recipe;
import kr.bruin.vstar.mes.repository.PlasmaTreatmentRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.util.List;

@Slf4j
@Service
@RequiredArgsConstructor
public class PlasmaWettabilityService {
    
    private final PlasmaTreatmentRepository plasmaRepository;
    
    // Wettability model parameters (calibrated)
    @Value("${wettability.theta.infinity:65.0}")
    private double thetaInfinity;
    
    @Value("${wettability.tau:3600000}") // 1 hour in ms
    private double tau;
    
    @Value("${wettability.dose.a:55.0}")
    private double doseA;
    
    @Value("${wettability.dose.b:8.0}")
    private double doseB;
    
    @Value("${wettability.dose.c:100.0}")
    private double doseC;
    
    @Value("${wettability.threshold.angle:50.0}")
    private double thresholdAngle;
    
    public void annotate(DispenseMeasurement dispense) {
        annotate(dispense, null);
    }

    /**
     * Estimates the contact angle at the moment of dispensing and flags the unit
     * if its surface is suspect.
     *
     * MUST be called before the measurement is persisted. The method mutates the
     * instance in place and there is no post-save update path, so calling it
     * after the save leaves wettability_angle_deg and wettability_risk_flag NULL
     * on every row — which silently disables the P3 model and fails AC-4. This
     * is the most frequently broken line in the codebase.
     *
     * @param recipe the unit's recipe, for the elapsed-time ceiling; may be null
     */
    public void annotate(DispenseMeasurement dispense, Recipe recipe) {
        if (dispense.getPlasmaToDispenseMs() == null) {
            log.warn("No plasma to dispense time for unit: {}", dispense.getUnitId());
            return;
        }

        // Get plasma treatment data
        PlasmaTreatment plasma = plasmaRepository.findByUnitId(dispense.getUnitId())
            .orElse(null);

        if (plasma == null) {
            log.warn("No plasma treatment found for unit: {}", dispense.getUnitId());
            return;
        }

        // Calculate initial contact angle based on dose
        double dose = plasma.getDoseComputed() != null
            ? plasma.getDoseComputed()
            : plasma.calculateDose();
        double theta0 = calculateInitialAngle(dose);

        // Calculate current contact angle based on elapsed time
        double elapsedMs = dispense.getPlasmaToDispenseMs();
        double currentAngle = calculateCurrentAngle(theta0, elapsedMs);

        // Two independent conditions, either of which raises the flag:
        //   (1) the physics model says the surface recovered past threshold;
        //   (2) the recipe's allowed elapsed time was exceeded.
        // (2) is a deliberate safety net — it still trips when the model
        // parameters are not trusted, which matters while they remain
        // provisional literature values pending calibration.
        boolean byModel = currentAngle > thresholdAngle;
        boolean byTime = recipe != null
            && recipe.getMaxPlasmaToDispenseMs() != null
            && elapsedMs > recipe.getMaxPlasmaToDispenseMs();

        dispense.setWettabilityAngleDeg(currentAngle);
        dispense.setWettabilityRiskFlag(byModel || byTime);

        log.debug("Unit {} - Dose: {}, Time: {}ms, Angle: {}°, Risk: {} (model={}, time={})",
            dispense.getUnitId(), dose, elapsedMs,
            String.format("%.1f", currentAngle),
            dispense.getWettabilityRiskFlag(), byModel, byTime);
    }

    /**
     * θ₀ = a − b·ln(1 + dose/c), clamped to a physically meaningful range.
     *
     * Unclamped, a large dose drives θ₀ negative — a contact angle below zero is
     * meaningless and would propagate into the stored measurement as if it were
     * real. The floor of 5° is well under any surface this line handles.
     */
    private double calculateInitialAngle(double dose) {
        double theta0 = doseA - doseB * Math.log1p(Math.max(0, dose) / doseC);
        return Math.max(5.0, Math.min(thetaInfinity, theta0));
    }

    /**
     * θ(t) = θ∞ − (θ∞ − θ₀)·exp(−t/τ), with t in milliseconds.
     *
     * Recovery is asymptotic to θ∞ and never overshoots it, so the result is
     * capped there; a negative elapsed time (clock skew between the ST04 and
     * ST05 timestamps) is treated as zero rather than amplifying the angle.
     */
    private double calculateCurrentAngle(double theta0, double elapsedMs) {
        double exponentialFactor = Math.exp(-Math.max(0, elapsedMs) / tau);
        double recovered = thetaInfinity - (thetaInfinity - theta0) * exponentialFactor;
        return Math.min(thetaInfinity, recovered);
    }
    
    public boolean shouldPurge(DispenseMeasurement dispense) {
        return dispense.getWettabilityRiskFlag() != null && 
               dispense.getWettabilityRiskFlag();
    }
    
    public WettabilityStats calculateStats(List<DispenseMeasurement> measurements) {
        if (measurements.isEmpty()) {
            return new WettabilityStats(0, 0, 0, 0);
        }
        
        double avgAngle = measurements.stream()
            .filter(m -> m.getWettabilityAngleDeg() != null)
            .mapToDouble(DispenseMeasurement::getWettabilityAngleDeg)
            .average()
            .orElse(0);
        
        long riskCount = measurements.stream()
            .filter(m -> m.getWettabilityRiskFlag() != null && m.getWettabilityRiskFlag())
            .count();
        
        double maxAngle = measurements.stream()
            .filter(m -> m.getWettabilityAngleDeg() != null)
            .mapToDouble(DispenseMeasurement::getWettabilityAngleDeg)
            .max()
            .orElse(0);
        
        double minAngle = measurements.stream()
            .filter(m -> m.getWettabilityAngleDeg() != null)
            .mapToDouble(DispenseMeasurement::getWettabilityAngleDeg)
            .min()
            .orElse(0);
        
        return new WettabilityStats(avgAngle, riskCount, maxAngle, minAngle);
    }
    
    public record WettabilityStats(
        double avgAngle,
        long riskCount,
        double maxAngle,
        double minAngle
    ) {}
}