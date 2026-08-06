package kr.bruin.vstar.mes.service;

import kr.bruin.vstar.mes.domain.*;
import kr.bruin.vstar.mes.repository.*;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.*;

/**
 * Genealogy lookup — the reason this system exists.
 *
 * Constitution V: the unit of traceability is the individual cartridge. A recall
 * question is "which blister, which pocket", and it has to be answerable in
 * seconds (AC-2 requires P95 under 5 s). Everything here is therefore driven by
 * indexed lookups on unit_id, lot id and blister pack id — never by scanning.
 *
 * Lot resolution goes forward and backward: from a unit to the four lots that
 * went into it, and from a lot to every unit that consumed it.
 */
@Slf4j
@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class TraceabilityService {

    private final CartridgeUnitRepository unitRepository;
    private final MaterialLotRepository lotRepository;
    private final PlasmaTreatmentRepository plasmaRepository;
    private final DispenseMeasurementRepository dispenseRepository;
    private final InsertMeasurementRepository insertRepository;

    /** Unit summary plus its station measurements. Null when the unit is unknown. */
    public Map<String, Object> traceUnit(String unitId) {
        CartridgeUnit unit = unitRepository.findByUnitId(unitId).orElse(null);
        if (unit == null) {
            return null;
        }

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("unit", unitSummary(unit));
        result.put("genealogy", genealogyOf(unit));
        result.put("measurements", measurementsOf(unitId));
        return result;
    }

    /** Every unit that consumed a lot — the recall direction. */
    public Map<String, Object> traceLot(String lotNo) {
        MaterialLot lot = lotRepository.findByLotNo(lotNo).orElse(null);
        if (lot == null) {
            return null;
        }

        List<CartridgeUnit> units = unitRepository.findByMaterialLot(lot.getId());

        // Which blisters are affected is the actionable output of a recall:
        // "quarantine these packs" beats a list of several thousand unit ids.
        Map<String, List<Integer>> affectedPacks = new TreeMap<>();
        for (CartridgeUnit u : units) {
            if (u.getBlisterPackId() != null) {
                affectedPacks
                    .computeIfAbsent(u.getBlisterPackId(), k -> new ArrayList<>())
                    .add(u.getPocketIndex());
            }
        }
        affectedPacks.values().forEach(Collections::sort);

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("lot", lotSummary(lot));
        result.put("unitCount", units.size());
        result.put("units", units.stream().map(this::unitSummary).toList());
        result.put("affectedBlisterPacks", affectedPacks);
        return result;
    }

    /** Units in one blister pack, ordered by pocket. */
    public List<CartridgeUnit> traceBlisterPack(String packId) {
        return unitRepository.findByBlisterPackId(packId);
    }

    /**
     * Filtered search. All parameters are optional strings coming straight off
     * the request body; an unparseable date is reported rather than silently
     * widened to "everything", because a recall search that quietly returns the
     * wrong window is worse than one that errors.
     */
    public Map<String, Object> search(String startDate, String endDate, String lotNo, String qualityStatus) {
        Map<String, Object> result = new LinkedHashMap<>();
        List<String> warnings = new ArrayList<>();

        Instant from = parseInstant(startDate, warnings, "startDate");
        Instant to = parseInstant(endDate, warnings, "endDate");

        List<CartridgeUnit> units;
        if (lotNo != null && !lotNo.isBlank()) {
            MaterialLot lot = lotRepository.findByLotNo(lotNo).orElse(null);
            units = lot == null ? List.of() : unitRepository.findByMaterialLot(lot.getId());
            if (lot == null) {
                warnings.add("Unknown lot number: " + lotNo);
            }
        } else if (from != null && to != null) {
            units = unitRepository.findByPeriod(from, to);
        } else {
            units = List.of();
            warnings.add("Provide either lotNo, or both startDate and endDate");
        }

        if (from != null && to != null && (lotNo != null && !lotNo.isBlank())) {
            units = units.stream()
                .filter(u -> u.getStartedAt() != null
                    && !u.getStartedAt().isBefore(from)
                    && !u.getStartedAt().isAfter(to))
                .toList();
        }

        if (qualityStatus != null && !qualityStatus.isBlank()) {
            String wanted = UnitStatus.from(qualityStatus).name();
            units = units.stream()
                .filter(u -> wanted.equals(UnitStatus.from(u.getQualityStatus()).name()))
                .toList();
        }

        result.put("criteria", Map.of(
            "startDate", String.valueOf(startDate),
            "endDate", String.valueOf(endDate),
            "lotNo", String.valueOf(lotNo),
            "qualityStatus", String.valueOf(qualityStatus)));
        result.put("count", units.size());
        result.put("units", units.stream().map(this::unitSummary).toList());
        if (!warnings.isEmpty()) {
            result.put("warnings", warnings);
        }
        return result;
    }

    /**
     * The full genealogy record for one unit: four material lots, the recipe
     * version, the station measurements and the pack position.
     *
     * This is the answer to a recall enquiry. Null when the unit is unknown.
     */
    public Map<String, Object> getCompleteGenealogy(String unitId) {
        CartridgeUnit unit = unitRepository.findByUnitId(unitId).orElse(null);
        if (unit == null) {
            return null;
        }

        Map<String, Object> genealogy = genealogyOf(unit);

        // A gap here is the thing an audit actually cares about, so it is stated
        // explicitly rather than inferred from a missing key.
        List<String> missing = new ArrayList<>();
        if (unit.getBodyLot() == null) missing.add("bodyLot");
        if (unit.getVesselLot() == null) missing.add("vesselLot");
        if (unit.getCapLot() == null) missing.add("capLot");
        if (unit.getSolutionLot() == null) missing.add("solutionLot");
        if (unit.getBlisterPackId() == null) missing.add("blisterPackId");
        if (unit.getPocketIndex() == null) missing.add("pocketIndex");

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("unit", unitSummary(unit));
        result.put("genealogy", genealogy);
        result.put("measurements", measurementsOf(unitId));
        result.put("complete", missing.isEmpty());
        result.put("missing", missing);
        return result;
    }

    // ------------------------------------------------------------------

    private Map<String, Object> unitSummary(CartridgeUnit unit) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("unitId", unit.getUnitId());
        m.put("state", unit.getState());
        m.put("qualityStatus", unit.getQualityStatus());
        m.put("rejectReason", unit.getRejectReason());
        m.put("startedAt", unit.getStartedAt());
        m.put("completedAt", unit.getCompletedAt());
        m.put("blisterPackId", unit.getBlisterPackId());
        m.put("pocketIndex", unit.getPocketIndex());
        return m;
    }

    private Map<String, Object> genealogyOf(CartridgeUnit unit) {
        Map<String, Object> g = new LinkedHashMap<>();
        g.put("bodyLot", lotSummary(unit.getBodyLot()));
        g.put("vesselLot", lotSummary(unit.getVesselLot()));
        g.put("capLot", lotSummary(unit.getCapLot()));
        g.put("solutionLot", lotSummary(unit.getSolutionLot()));
        g.put("recipe", recipeSummary(unit.getRecipe()));
        g.put("blisterPackId", unit.getBlisterPackId());
        g.put("pocketIndex", unit.getPocketIndex());
        return g;
    }

    private Map<String, Object> lotSummary(MaterialLot lot) {
        if (lot == null) {
            return null;
        }
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", lot.getId());
        m.put("lotNo", lot.getLotNo());
        m.put("type", lot.getType());
        m.put("supplier", lot.getSupplier());
        m.put("receivedAt", lot.getReceivedAt());
        m.put("expiryDate", lot.getExpiryDate());
        m.put("qualityStatus", lot.getQualityStatus());
        return m;
    }

    private Map<String, Object> recipeSummary(Recipe recipe) {
        if (recipe == null) {
            return null;
        }
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", recipe.getId());
        m.put("recipeCode", recipe.getRecipeCode());
        m.put("version", recipe.getVersion());
        m.put("status", recipe.getStatus());
        m.put("targetVolumeMl", recipe.getTargetVolumeMl());
        m.put("maxPlasmaToDispenseMs", recipe.getMaxPlasmaToDispenseMs());
        return m;
    }

    private Map<String, Object> measurementsOf(String unitId) {
        Map<String, Object> m = new LinkedHashMap<>();

        insertRepository.findByUnitId(unitId).ifPresentOrElse(insert -> {
            Map<String, Object> i = new LinkedHashMap<>();
            i.put("station", insert.getStation());
            i.put("peakForceN", insert.getPeakForceN());
            i.put("anomalyScore", insert.getAnomalyScore());
            i.put("curvePoints", insert.curveLength());
            i.put("measuredAt", insert.getMeasuredAt());
            m.put("insert", i);
        }, () -> m.put("insert", null));

        plasmaRepository.findByUnitId(unitId).ifPresentOrElse(plasma -> {
            Map<String, Object> p = new LinkedHashMap<>();
            p.put("station", plasma.getStation());
            p.put("powerW", plasma.getPowerW());
            p.put("durationMs", plasma.getDurationMs());
            p.put("doseComputed", plasma.getDoseComputed());
            p.put("exitTimestamp", plasma.getExitTimestamp());
            p.put("measuredAt", plasma.getMeasuredAt());
            m.put("plasma", p);
        }, () -> m.put("plasma", null));

        dispenseRepository.findByUnitId(unitId).ifPresentOrElse(dispense -> {
            Map<String, Object> d = new LinkedHashMap<>();
            d.put("station", dispense.getStation());
            d.put("channel", dispense.getChannel());
            d.put("targetMl", dispense.getTargetMl());
            d.put("pumpMl", dispense.getPumpMl());
            d.put("visionMl", dispense.getVisionMl());
            d.put("entryTimestamp", dispense.getEntryTimestamp());
            // Constitution VII: elapsed time is a quality variable in its own
            // right, so it travels with the genealogy record, not just with the
            // prediction features.
            d.put("plasmaToDispenseMs", dispense.getPlasmaToDispenseMs());
            d.put("wettabilityAngleDeg", dispense.getWettabilityAngleDeg());
            d.put("wettabilityRiskFlag", dispense.getWettabilityRiskFlag());
            d.put("temperatureC", dispense.getTemperatureC());
            d.put("measuredAt", dispense.getMeasuredAt());
            m.put("dispense", d);
        }, () -> m.put("dispense", null));

        return m;
    }

    private Instant parseInstant(String value, List<String> warnings, String field) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return Instant.parse(value.trim());
        } catch (DateTimeParseException e) {
            warnings.add("Unparseable " + field + " (expected ISO-8601 instant): " + value);
            return null;
        }
    }
}
