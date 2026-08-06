package kr.bruin.vstar.mes.service;

import kr.bruin.vstar.mes.domain.SatEvaluation;
import kr.bruin.vstar.mes.repository.SatEvaluationRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import java.time.Duration;
import java.time.Instant;
import java.util.*;

/**
 * Contractual SAT determination.
 *
 * Two constitutional constraints shape this class:
 *
 * Constitution VIII — the judgment formula is configuration, not code, and every
 * judgment records the configuration it used. That is why the report always
 * carries numerator and denominator for each rate, the threshold, which metric
 * the threshold was applied to, the warm-up exclusion and the excluded downtime
 * categories. "How did you arrive at that number" has to be answerable on the
 * SAT floor with only the stored snapshot in hand.
 *
 * AC-9 — recomputing the same period with the same settings must return the
 * same result. Nothing here may depend on wall-clock time or on iteration order.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class SATService {

    private final SatAndSpcService satAndSpcService;
    private final SatEvaluationRepository satRepository;

    /**
     * Evaluate and persist a judgment for the window.
     *
     * The snapshot is written by {@link SatAndSpcService#evaluate}; the schema
     * blocks UPDATE and DELETE on it, so this is append-only by construction.
     */
    public Map<String, Object> generateSATReport(Instant startTime, Instant endTime) {
        return generateSATReport(startTime, endTime, "system");
    }

    public Map<String, Object> generateSATReport(Instant startTime, Instant endTime, String evaluatedBy) {
        if (startTime == null || endTime == null || !startTime.isBefore(endTime)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                "Evaluation period must have from < to");
        }

        SatEvaluation evaluation = satAndSpcService.evaluate(startTime, endTime, evaluatedBy);
        return toReport(evaluation);
    }

    /**
     * PDF rendering is not implemented.
     *
     * Answered as 501 rather than with an empty or placeholder document: a SAT
     * report is a contractual deliverable, and a blank PDF that looks like one
     * is worse than an honest refusal. Implementing it needs a PDF library and a
     * CJK-capable embedded font, neither of which is on the classpath.
     */
    public byte[] generatePDFReport(Map<String, Object> reportData) {
        throw new ResponseStatusException(HttpStatus.NOT_IMPLEMENTED,
            "SAT PDF rendering is not implemented yet. Use GET /api/v1/sat for the JSON report.");
    }

    /** Historical judgments, most recent first. */
    public Map<String, Object> getSATTrends(int days) {
        int window = Math.max(1, days);
        Instant to = Instant.now();
        Instant from = to.minus(Duration.ofDays(window));

        List<SatEvaluation> evaluations = satRepository.findByPeriodToBetween(from, to);

        List<Map<String, Object>> points = new ArrayList<>();
        for (SatEvaluation e : evaluations) {
            Map<String, Object> point = new LinkedHashMap<>();
            point.put("evaluationId", e.getEvaluationId());
            point.put("periodFrom", e.getPeriodFrom());
            point.put("periodTo", e.getPeriodTo());
            point.put("availabilityPct", e.getAvailabilityPct());
            point.put("performancePct", e.getPerformancePct());
            point.put("qualityPct", e.getQualityPct());
            point.put("oeePct", e.getOeePct());
            point.put("result", e.getResult());
            point.put("thresholdPct", e.getThresholdPct());
            point.put("appliesTo", e.getAppliesTo());
            points.add(point);
        }

        Map<String, Object> response = new LinkedHashMap<>();
        response.put("days", window);
        response.put("from", from);
        response.put("to", to);
        response.put("count", points.size());
        response.put("evaluations", points);
        response.put("passRate", points.isEmpty() ? null
            : 100.0 * points.stream().filter(p -> "PASS".equals(p.get("result"))).count() / points.size());
        return response;
    }

    /**
     * Runtime override of the judgment configuration.
     *
     * Deliberately refused. The SAT threshold, the metric it applies to and the
     * warm-up exclusion are contract terms (open items NC-2..NC-5); letting them
     * be changed by an unauthenticated POST would mean a judgment could be
     * altered after the fact with no record of who changed what. They belong in
     * the deployment configuration, where the change is versioned and the
     * snapshot records the value that was live.
     */
    public void updateConfiguration(double threshold, String appliesTo, int warmupMinutes) {
        log.warn("Rejected runtime SAT config change (threshold={}, appliesTo={}, warmup={}min) — "
                + "SAT criteria are contractual and must be set via SAT_* configuration",
            threshold, appliesTo, warmupMinutes);
        throw new ResponseStatusException(HttpStatus.CONFLICT,
            "SAT criteria are contractual. Change them via SAT_THRESHOLD_PCT / "
            + "SAT_THRESHOLD_APPLIES_TO / SAT_WARMUP_EXCLUDE_MINUTES and redeploy, so that the "
            + "change is versioned and every judgment snapshot records the settings it used.");
    }

    // ------------------------------------------------------------------

    /**
     * Flattens a stored judgment into the report shape.
     *
     * Numerators and denominators are always present alongside the rates — a
     * report listing only result percentages is not usable as SAT-floor
     * evidence, because the first question asked is always what was in the
     * denominator.
     */
    private Map<String, Object> toReport(SatEvaluation e) {
        Map<String, Object> config = new LinkedHashMap<>();
        config.put("thresholdPct", e.getThresholdPct());
        config.put("appliesTo", e.getAppliesTo());
        config.put("warmupExcludedMinutes", e.getWarmupExcludedMinutes());
        config.put("excludeCategories", e.getExcludeCategories() == null
            ? List.of() : Arrays.asList(e.getExcludeCategories()));

        Map<String, Object> basis = new LinkedHashMap<>();
        basis.put("totalTimeSeconds", e.getTotalTimeSeconds());
        basis.put("availableTimeSeconds", e.getAvailableTimeSeconds());
        basis.put("performanceTimeSeconds", e.getPerformanceTimeSeconds());
        basis.put("totalUnitsProduced", e.getTotalUnitsProduced());
        basis.put("qualityUnitsProduced", e.getQualityUnitsProduced());

        Map<String, Object> metrics = new LinkedHashMap<>();
        metrics.put("availabilityPct", e.getAvailabilityPct());
        metrics.put("performancePct", e.getPerformancePct());
        metrics.put("qualityPct", e.getQualityPct());
        metrics.put("oeePct", e.getOeePct());

        Map<String, Object> report = new LinkedHashMap<>();
        report.put("evaluationId", e.getEvaluationId());
        report.put("periodFrom", e.getPeriodFrom());
        report.put("periodTo", e.getPeriodTo());
        report.put("result", e.getResult());
        report.put("judgedMetric", e.getAppliesTo());
        report.put("judgedValue", judgedValue(e));
        report.put("metrics", metrics);
        report.put("basis", basis);
        report.put("config", config);
        report.put("evaluatedAt", e.getEvaluatedAt());
        report.put("evaluatedBy", e.getEvaluatedBy());
        return report;
    }

    private Double judgedValue(SatEvaluation e) {
        if (e.getAppliesTo() == null) {
            return e.getAvailabilityPct();
        }
        return switch (e.getAppliesTo()) {
            case "QUALITY" -> e.getQualityPct();
            case "OEE" -> e.getOeePct();
            case "PERFORMANCE" -> e.getPerformancePct();
            default -> e.getAvailabilityPct();
        };
    }
}
