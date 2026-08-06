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

/**
 * Unit assembly — the heart of this system.
 *
 * Takes the snapshot the edge gateway latched at index-done and reassembles it
 * into a cartridge entity. Because the PLC latches every station's values on the
 * same trigger, the values in one message all belong to the same unit; polling
 * stations independently at a 5.4 s takt would return values from different
 * units and make attribution a guess.
 *
 * Processing order matters. Wettability must be annotated onto the dispense
 * measurement BEFORE it is persisted — see {@link #handleSt05}.
 *
 * Idempotency: duplicate delivery is normal operation, not an error. The spill
 * buffer retries at record granularity, so the same snapshot can legitimately
 * arrive twice. Every station handler therefore checks for an existing row
 * before inserting.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class UnitAssembler {

    private static final int CHANNEL_COUNT = 5;
    private static final double DEFAULT_TARGET_ML = 10.0;

    private final CartridgeUnitRepository unitRepository;
    private final PlasmaTreatmentRepository plasmaRepository;
    private final DispenseMeasurementRepository dispenseRepository;
    private final InsertMeasurementRepository insertRepository;
    private final RecipeRepository recipeRepository;
    private final PlasmaWettabilityService wettabilityService;

    /**
     * Consumes one index-triggered snapshot.
     *
     * Failures are rethrown, never swallowed. Letting the listener return
     * normally commits the offset, so catching an assembly error here would
     * advance past a measurement that was never stored — a silent loss. Losing a
     * measurement is worse than reprocessing one, and reprocessing is harmless
     * because assembly is idempotent per (unit_id, station).
     */
    @KafkaListener(topics = "vstar.unit.snapshot", groupId = "mes-core")
    @Transactional
    public void handleUnitSnapshot(Map<String, Object> snapshot) {
        String unitId = asString(snapshot.get("unit_id"));
        if (unitId == null || unitId.isBlank()) {
            // Not retryable: no id means no cartridge to attribute this to, and
            // redelivering will not conjure one. Log and let the offset advance.
            log.warn("Discarding snapshot without unit_id: keys={}", snapshot.keySet());
            return;
        }

        try {
            log.debug("Processing unit snapshot: {}", unitId);

            // The unit row must exist before any measurement references it: the
            // measurement tables carry foreign keys to cartridge_unit(unit_id),
            // so persisting the parent first is what makes the genealogy link
            // enforceable by the database rather than by convention.
            CartridgeUnit unit = unitRepository.findByUnitId(unitId)
                .orElseGet(() -> unitRepository.save(createNewUnit(unitId)));

            processStationData(unit, snapshot);
            updateUnitState(unit, snapshot);

            unitRepository.save(unit);

        } catch (Exception e) {
            log.error("Failed to assemble unit {} — not acknowledging so it is redelivered", unitId, e);
            throw new IllegalStateException("Unit assembly failed for " + unitId, e);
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
        // Several stations arriving in one snapshot is normal — the PLC latches
        // them all on the same index pulse.
        if (snapshot.containsKey("ST02 Insert Force")) {
            handleSt02(unit, snapshot);
        }
        if (snapshot.containsKey("ST04 Plasma Power")) {
            handleSt04(unit, snapshot);
        }
        if (hasAnyChannel(snapshot)) {
            handleSt05(unit, snapshot);
        }
        if (snapshot.containsKey("ST06 Capping Result")) {
            handleSt06(unit, snapshot);
        }
        if (snapshot.containsKey("ST07 Vision Result")) {
            handleSt07(unit, snapshot);
        }
    }

    private void handleSt02(CartridgeUnit unit, Map<String, Object> data) {
        if (insertRepository.existsByUnitId(unit.getUnitId())) {
            log.debug("ST02 already recorded for {} — redelivery", unit.getUnitId());
            return;
        }

        InsertMeasurement insert = new InsertMeasurement();
        insert.setUnitId(unit.getUnitId());
        insert.setStation("ST02");
        insert.setPeakForceN(getDouble(data, "ST02 Insert Force"));

        Object curve = data.get("ST02 Force Curve");
        if (curve instanceof List<?> points) {
            double[] curveData = points.stream()
                .filter(Objects::nonNull)
                .mapToDouble(v -> Double.parseDouble(v.toString()))
                .toArray();
            insert.setCurveData(curveData);
            insert.setAnomalyScore(calculateAnomalyScore(curveData));
        }

        insert.setMeasuredAt(Instant.now());
        insertRepository.save(insert);

        unit.setState("INSERTED");
    }

    private void handleSt04(CartridgeUnit unit, Map<String, Object> data) {
        if (plasmaRepository.existsByUnitId(unit.getUnitId())) {
            log.debug("ST04 already recorded for {} — redelivery", unit.getUnitId());
            unit.setState("PLASMA_TREATED");
            return;
        }

        PlasmaTreatment plasma = new PlasmaTreatment();
        plasma.setUnitId(unit.getUnitId());
        plasma.setStation("ST04");
        plasma.setPowerW(getInteger(data, "ST04 Plasma Power"));
        plasma.setDurationMs(getInteger(data, "ST04 Plasma Duration"));

        if (plasma.getPowerW() != null && plasma.getDurationMs() != null) {
            plasma.setDoseComputed(plasma.calculateDose());
        }

        // The exit timestamp anchors the elapsed-time measurement that the whole
        // wettability model rests on (Constitution VII). Losing it is worth a
        // warning, not a silent null.
        Instant exit = parseInstant(data.get("ST04 Exit Timestamp"));
        if (exit == null) {
            log.warn("Unit {} has no parseable ST04 exit timestamp — wettability will be unavailable",
                unit.getUnitId());
        }
        plasma.setExitTimestamp(exit);

        plasma.setMeasuredAt(Instant.now());
        plasmaRepository.save(plasma);

        unit.setState("PLASMA_TREATED");
    }

    /**
     * ST05 dispense, one row per unit.
     *
     * A cartridge passes through exactly one of the five channels, so exactly
     * one measurement is stored — the channel it actually went through. The
     * snapshot carries all five channel tags because the PLC latches the whole
     * station, not because five rows are owed.
     */
    private void handleSt05(CartridgeUnit unit, Map<String, Object> data) {
        if (dispenseRepository.existsByUnitId(unit.getUnitId())) {
            log.debug("ST05 already recorded for {} — redelivery", unit.getUnitId());
            unit.setState("DISPENSED");
            return;
        }

        Integer channel = detectChannel(data);
        if (channel == null) {
            // No partial row: a measurement without a channel cannot be charted
            // (Constitution VI) and would pollute the per-channel statistics.
            log.warn("Unit {} — could not identify the dispense channel; skipping the measurement",
                unit.getUnitId());
            return;
        }

        DispenseMeasurement dispense = new DispenseMeasurement();
        dispense.setUnitId(unit.getUnitId());
        dispense.setChannel(channel);
        dispense.setStation("ST05");
        dispense.setTargetMl(targetVolumeFor(unit));
        dispense.setPumpMl(getDouble(data, pumpKey(channel)));
        dispense.setVisionMl(getDouble(data, visionKey(channel)));
        dispense.setEntryTimestamp(parseInstant(data.get("ST05 Entry Timestamp")));
        dispense.setTemperatureC(getDouble(data, "ST05 Solution Temperature"));

        Long elapsedMs = getLong(data, "plasma_to_dispense_ms");
        if (elapsedMs != null) {
            dispense.setPlasmaToDispenseMs(elapsedMs.intValue());
        }

        dispense.setMeasuredAt(Instant.now());

        // ★★ MUST precede the save. annotate() mutates the instance in place and
        // there is no post-save update path, so reversing these two lines leaves
        // every wettability column NULL and collapses both the P3 model and AC-4.
        wettabilityService.annotate(dispense, unit.getRecipe());

        dispenseRepository.save(dispense);

        unit.setState("DISPENSED");
    }

    private void handleSt06(CartridgeUnit unit, Map<String, Object> data) {
        Boolean cappingResult = getBoolean(data, "ST06 Capping Result");
        if (cappingResult != null && !cappingResult) {
            unit.setQualityStatus(UnitStatus.REJECT.name());
            unit.setRejectReason("Capping failed");
        }
        unit.setState("CAPPED");
    }

    private void handleSt07(CartridgeUnit unit, Map<String, Object> data) {
        Boolean visionResult = getBoolean(data, "ST07 Vision Result");
        String rejectCode = asString(data.get("ST07 Reject Code"));

        if (visionResult != null && !visionResult) {
            unit.setQualityStatus(UnitStatus.REJECT.name());
            unit.setRejectReason("Vision reject: " + (rejectCode == null ? "unspecified" : rejectCode));
        } else if (unit.getQualityStatus() == null
                   || UnitStatus.PENDING.name().equals(unit.getQualityStatus())) {
            unit.setQualityStatus(UnitStatus.PASSED.name());
        }

        unit.setState("COMPLETED");
        unit.setCompletedAt(Instant.now());
    }

    private void updateUnitState(CartridgeUnit unit, Map<String, Object> snapshot) {
        // Blister position closes the genealogy: "which pack, which pocket" is
        // the question a recall actually asks (Constitution V).
        if (snapshot.containsKey("blister_pack_id")) {
            unit.setBlisterPackId(asString(snapshot.get("blister_pack_id")));
            unit.setPocketIndex(getInteger(snapshot, "pocket_index"));
        }
    }

    // ------------------------------------------------------------------

    /**
     * Which of the five ST05 lanes this unit passed through.
     *
     * The PLC reports it directly; nothing else can. All five nozzles fire on
     * every index, so falling back to "first channel with a positive volume"
     * would put every unit on channel 1 and quietly flatten the per-channel
     * control charts into a single one — the exact pooling Constitution VI
     * forbids. The fallback therefore warns rather than passing silently.
     */
    private Integer detectChannel(Map<String, Object> data) {
        Integer reported = getInteger(data, "ST05 Active Channel");
        if (reported != null && reported >= 1 && reported <= CHANNEL_COUNT) {
            return reported;
        }

        for (int ch = 1; ch <= CHANNEL_COUNT; ch++) {
            Double pumped = getDouble(data, pumpKey(ch));
            if (pumped != null && pumped > 0) {
                log.warn("No ST05 Active Channel tag; attributing to channel {} by first positive volume. "
                         + "Per-channel SPC is not trustworthy without the PLC-reported channel.", ch);
                return ch;
            }
        }
        return null;
    }

    private boolean hasAnyChannel(Map<String, Object> data) {
        for (int ch = 1; ch <= CHANNEL_COUNT; ch++) {
            if (data.containsKey(pumpKey(ch))) {
                return true;
            }
        }
        return false;
    }

    private String pumpKey(int channel) {
        return "ST05 Channel " + channel + " Pump Volume";
    }

    private String visionKey(int channel) {
        return "ST05 Channel " + channel + " Vision Volume";
    }

    private double targetVolumeFor(CartridgeUnit unit) {
        if (unit.getRecipe() != null && unit.getRecipe().getTargetVolumeMl() != null) {
            return unit.getRecipe().getTargetVolumeMl();
        }
        return recipeRepository.findApprovedNewestFirst().stream()
            .findFirst()
            .map(Recipe::getTargetVolumeMl)
            .orElse(DEFAULT_TARGET_ML);
    }

    private Double getDouble(Map<String, Object> data, String key) {
        Object value = data.get(key);
        if (value == null) return null;
        if (value instanceof Number n) return n.doubleValue();
        try {
            return Double.parseDouble(value.toString());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private Integer getInteger(Map<String, Object> data, String key) {
        Object value = data.get(key);
        if (value == null) return null;
        if (value instanceof Number n) return n.intValue();
        try {
            return Integer.parseInt(value.toString());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /**
     * JSON numbers deserialize as Integer or Long depending on magnitude, so
     * this must not cast directly — a short elapsed time arrives as an Integer
     * and a blind (Long) cast would throw on exactly the common case.
     */
    private Long getLong(Map<String, Object> data, String key) {
        Object value = data.get(key);
        if (value == null) return null;
        if (value instanceof Number n) return n.longValue();
        try {
            return Long.parseLong(value.toString());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private Boolean getBoolean(Map<String, Object> data, String key) {
        Object value = data.get(key);
        if (value == null) return null;
        if (value instanceof Boolean b) return b;
        return Boolean.parseBoolean(value.toString());
    }

    private String asString(Object value) {
        return value == null ? null : value.toString();
    }

    private Instant parseInstant(Object value) {
        if (value == null) return null;
        try {
            return Instant.parse(value.toString());
        } catch (Exception e) {
            log.warn("Unparseable timestamp '{}'", value);
            return null;
        }
    }

    private double calculateAnomalyScore(double[] curveData) {
        if (curveData == null || curveData.length == 0) return 0.0;

        double max = Arrays.stream(curveData).max().orElse(0);
        double expectedMax = 150.0;

        return Math.abs(max - expectedMax) / expectedMax;
    }
}
