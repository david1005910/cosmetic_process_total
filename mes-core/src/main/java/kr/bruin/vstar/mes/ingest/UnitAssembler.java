package kr.bruin.vstar.mes.ingest;

import kr.bruin.vstar.mes.domain.*;
import kr.bruin.vstar.mes.repository.*;
import kr.bruin.vstar.mes.service.PlasmaWettabilityService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.*;

@Slf4j
@Service
@RequiredArgsConstructor
public class UnitAssembler {
    
    private final CartridgeUnitRepository unitRepository;
    private final PlasmaTreatmentRepository plasmaRepository;
    private final DispenseMeasurementRepository dispenseRepository;
    private final InsertMeasurementRepository insertRepository;
    private final PlasmaWettabilityService wettabilityService;
    
    @KafkaListener(topics = "vstar.unit.snapshot", groupId = "mes-core")
    @Transactional
    public void handleUnitSnapshot(Map<String, Object> snapshot) {
        try {
            String unitId = (String) snapshot.get("unit_id");
            if (unitId == null) {
                log.warn("Received snapshot without unit_id");
                return;
            }
            
            log.debug("Processing unit snapshot: {}", unitId);
            
            // Get or create unit
            CartridgeUnit unit = unitRepository.findByUnitId(unitId)
                .orElseGet(() -> createNewUnit(unitId));
            
            // Process station-specific data
            processStationData(unit, snapshot);
            
            // Update unit state
            updateUnitState(unit, snapshot);
            
            unitRepository.save(unit);
            
        } catch (Exception e) {
            log.error("Failed to process unit snapshot", e);
        }
    }
    
    private CartridgeUnit createNewUnit(String unitId) {
        CartridgeUnit unit = new CartridgeUnit();
        unit.setUnitId(unitId);
        unit.setState("CREATED");
        unit.setStartedAt(Instant.now());
        return unit;
    }
    
    private void processStationData(CartridgeUnit unit, Map<String, Object> snapshot) {
        // ST02 - Insert measurement
        if (snapshot.containsKey("ST02 Insert Force")) {
            handleSt02(unit, snapshot);
        }
        
        // ST04 - Plasma treatment
        if (snapshot.containsKey("ST04 Plasma Power")) {
            handleSt04(unit, snapshot);
        }
        
        // ST05 - Dispense
        if (snapshot.containsKey("ST05 Channel 1 Pump Volume")) {
            handleSt05(unit, snapshot);
        }
        
        // ST06 - Capping
        if (snapshot.containsKey("ST06 Capping Result")) {
            handleSt06(unit, snapshot);
        }
        
        // ST07 - Final inspection
        if (snapshot.containsKey("ST07 Vision Result")) {
            handleSt07(unit, snapshot);
        }
    }
    
    private void handleSt02(CartridgeUnit unit, Map<String, Object> data) {
        InsertMeasurement insert = new InsertMeasurement();
        insert.setUnitId(unit.getUnitId());
        insert.setStation("ST02");
        insert.setPeakForceN(getDouble(data, "ST02 Insert Force"));
        
        // Process force curve if available
        if (data.containsKey("ST02 Force Curve")) {
            Object curve = data.get("ST02 Force Curve");
            if (curve instanceof List) {
                double[] curveData = ((List<?>) curve).stream()
                    .mapToDouble(v -> Double.parseDouble(v.toString()))
                    .toArray();
                insert.setCurveData(curveData);
                insert.setAnomalyScore(calculateAnomalyScore(curveData));
            }
        }
        
        insert.setMeasuredAt(Instant.now());
        insertRepository.save(insert);
        
        unit.setState("INSERTED");
    }
    
    private void handleSt04(CartridgeUnit unit, Map<String, Object> data) {
        PlasmaTreatment plasma = new PlasmaTreatment();
        plasma.setUnitId(unit.getUnitId());
        plasma.setStation("ST04");
        plasma.setPowerW(getInteger(data, "ST04 Plasma Power"));
        plasma.setDurationMs(getInteger(data, "ST04 Plasma Duration"));
        
        // Calculate dose
        double dose = plasma.getPowerW() * plasma.getDurationMs() / 1000.0;
        plasma.setDoseComputed(dose);
        
        // Store exit timestamp
        String exitTime = (String) data.get("ST04 Exit Timestamp");
        if (exitTime != null) {
            plasma.setExitTimestamp(Instant.parse(exitTime));
        }
        
        plasma.setMeasuredAt(Instant.now());
        plasmaRepository.save(plasma);
        
        unit.setState("PLASMA_TREATED");
    }
    
    private void handleSt05(CartridgeUnit unit, Map<String, Object> data) {
        // Process all 5 channels
        for (int ch = 1; ch <= 5; ch++) {
            String pumpKey = "ST05 Channel " + ch + " Pump Volume";
            String visionKey = "ST05 Channel " + ch + " Vision Volume";
            
            if (data.containsKey(pumpKey)) {
                DispenseMeasurement dispense = new DispenseMeasurement();
                dispense.setUnitId(unit.getUnitId());
                dispense.setChannel(ch);
                dispense.setStation("ST05");
                dispense.setTargetMl(10.0); // From recipe
                dispense.setPumpMl(getDouble(data, pumpKey));
                dispense.setVisionMl(getDouble(data, visionKey));
                
                // Entry timestamp
                String entryTime = (String) data.get("ST05 Entry Timestamp");
                if (entryTime != null) {
                    dispense.setEntryTimestamp(Instant.parse(entryTime));
                }
                
                // Calculate plasma to dispense time
                Long plasmaToDispenseMs = (Long) data.get("plasma_to_dispense_ms");
                if (plasmaToDispenseMs != null) {
                    dispense.setPlasmaToDispenseMs(plasmaToDispenseMs.intValue());
                }
                
                // Temperature
                dispense.setTemperatureC(getDouble(data, "ST05 Solution Temperature"));
                
                // CRITICAL: Annotate wettability BEFORE save
                wettabilityService.annotate(dispense);
                
                dispense.setMeasuredAt(Instant.now());
                dispenseRepository.save(dispense);
            }
        }
        
        unit.setState("DISPENSED");
    }
    
    private void handleSt06(CartridgeUnit unit, Map<String, Object> data) {
        Boolean cappingResult = (Boolean) data.get("ST06 Capping Result");
        if (cappingResult != null && !cappingResult) {
            unit.setQualityStatus("FAILED");
            unit.setRejectReason("Capping failed");
        }
        unit.setState("CAPPED");
    }
    
    private void handleSt07(CartridgeUnit unit, Map<String, Object> data) {
        Boolean visionResult = (Boolean) data.get("ST07 Vision Result");
        String rejectCode = (String) data.get("ST07 Reject Code");
        
        if (visionResult != null && !visionResult) {
            unit.setQualityStatus("FAILED");
            unit.setRejectReason("Vision reject: " + rejectCode);
        } else if (unit.getQualityStatus() == null) {
            unit.setQualityStatus("PASSED");
        }
        
        unit.setState("COMPLETED");
        unit.setCompletedAt(Instant.now());
    }
    
    private void updateUnitState(CartridgeUnit unit, Map<String, Object> snapshot) {
        // Update genealogy if available
        if (snapshot.containsKey("body_lot")) {
            // In real implementation, resolve lot IDs from lot numbers
        }
        
        // Update blister pack assignment
        if (snapshot.containsKey("blister_pack_id")) {
            unit.setBlisterPackId((String) snapshot.get("blister_pack_id"));
            unit.setPocketIndex(getInteger(snapshot, "pocket_index"));
        }
    }
    
    private Double getDouble(Map<String, Object> data, String key) {
        Object value = data.get(key);
        if (value == null) return null;
        if (value instanceof Number) return ((Number) value).doubleValue();
        return Double.parseDouble(value.toString());
    }
    
    private Integer getInteger(Map<String, Object> data, String key) {
        Object value = data.get(key);
        if (value == null) return null;
        if (value instanceof Number) return ((Number) value).intValue();
        return Integer.parseInt(value.toString());
    }
    
    private double calculateAnomalyScore(double[] curveData) {
        // Simplified anomaly detection - in real implementation use proper algorithm
        if (curveData == null || curveData.length == 0) return 0.0;
        
        double max = Arrays.stream(curveData).max().orElse(0);
        double expectedMax = 150.0; // Expected peak force
        
        return Math.abs(max - expectedMax) / expectedMax;
    }
}