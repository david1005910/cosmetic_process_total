package kr.bruin.vstar.mes.service;

import kr.bruin.vstar.mes.domain.DispenseMeasurement;
import kr.bruin.vstar.mes.domain.PlasmaTreatment;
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
        double dose = plasma.getDoseComputed();
        double theta0 = calculateInitialAngle(dose);
        
        // Calculate current contact angle based on elapsed time
        double elapsedMs = dispense.getPlasmaToDispenseMs();
        double currentAngle = calculateCurrentAngle(theta0, elapsedMs);
        
        // Set wettability fields
        dispense.setWettabilityAngleDeg(currentAngle);
        dispense.setWettabilityRiskFlag(currentAngle > thresholdAngle);
        
        log.debug("Unit {} - Dose: {}, Time: {}ms, Angle: {}°, Risk: {}",
            dispense.getUnitId(), dose, elapsedMs, 
            String.format("%.1f", currentAngle), 
            dispense.getWettabilityRiskFlag());
    }
    
    private double calculateInitialAngle(double dose) {
        // θ₀ = a − b·ln(1 + dose/c)
        return doseA - doseB * Math.log(1 + dose / doseC);
    }
    
    private double calculateCurrentAngle(double theta0, double elapsedMs) {
        // θ(t) = θ∞ − (θ∞ − θ₀)·exp(−t/τ)
        double exponentialFactor = Math.exp(-elapsedMs / tau);
        return thetaInfinity - (thetaInfinity - theta0) * exponentialFactor;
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