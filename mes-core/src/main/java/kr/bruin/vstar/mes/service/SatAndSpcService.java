package kr.bruin.vstar.mes.service;

import kr.bruin.vstar.mes.domain.*;
import kr.bruin.vstar.mes.repository.*;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.*;
import java.util.*;
import java.util.stream.Collectors;

@Slf4j
@Service
@RequiredArgsConstructor
public class SatAndSpcService {
    
    private final CartridgeUnitRepository unitRepository;
    private final ProductionEventRepository eventRepository;
    private final SatEvaluationRepository satRepository;
    private final DispenseMeasurementRepository dispenseRepository;
    
    @Value("${sat.threshold.pct:98.7}")
    private double satThresholdPct;
    
    @Value("${sat.threshold.applies-to:AVAILABILITY}")
    private String satAppliesTo;
    
    @Value("${sat.warmup.exclude.minutes:30}")
    private int warmupExcludeMinutes;
    
    @Value("${sat.exclude.categories:UTILITY,CHANGEOVER,PM}")
    private List<String> excludeCategories;

    /**
     * Contractual takt in milliseconds — the denominator of the performance rate.
     *
     * Not a literal in the formula: Constitution VIII requires the SAT formula to
     * live in configuration so that a judgment can be reproduced, and the takt
     * itself is still contractually open (6.0 s leaves 0 % margin against
     * 600 ea/hr, so 5.4-5.5 s is the working design value pending agreement).
     */
    @Value("${sat.contract.tact-ms:5400}")
    private double contractTactMs;
    
    @Transactional
    public SatEvaluation evaluate(Instant from, Instant to, String evaluatedBy) {
        log.info("Evaluating SAT from {} to {}", from, to);
        
        // Calculate time components
        long totalSeconds = Duration.between(from, to).getSeconds();
        
        // Exclude warmup period
        Instant effectiveFrom = from.plus(Duration.ofMinutes(warmupExcludeMinutes));
        
        // Get downtime events
        List<ProductionEvent> downtimeEvents = eventRepository
            .findByEventTypeAndPeriod("DOWNTIME", effectiveFrom, to);
        
        // Calculate excluded time
        long excludedSeconds = downtimeEvents.stream()
            .filter(e -> excludeCategories.contains(e.getCategory()))
            .mapToLong(ProductionEvent::durationSecondsOrZero)
            .sum();

        long availableSeconds = Math.max(0, totalSeconds - excludedSeconds);
        
        // Get production data
        List<CartridgeUnit> units = unitRepository.findByPeriod(effectiveFrom, to);
        
        int totalUnitsProduced = units.size();
        int goodUnitsProduced = (int) units.stream()
            .filter(u -> "PASSED".equals(u.getQualityStatus()))
            .count();
        
        // Calculate actual production time
        long productionSeconds = calculateProductionTime(units);
        
        // Calculate metrics.
        // Every rate guards its denominator: a window with no available time or
        // no units is a legitimate outcome (line down, warm-up swallowed the
        // whole window), and it must produce an honest 0 rather than NaN. A NaN
        // here would propagate into the persisted snapshot and make the judgment
        // unexplainable at audit.
        double availabilityPct = availableSeconds > 0
            ? (double) productionSeconds / availableSeconds * 100
            : 0;

        // Performance based on takt time
        double targetUnits = availableSeconds / (contractTactMs / 1000.0);
        double performancePct = targetUnits > 0
            ? Math.min(100.0, totalUnitsProduced / targetUnits * 100)
            : 0;

        // Quality
        double qualityPct = totalUnitsProduced > 0 ?
            (double) goodUnitsProduced / totalUnitsProduced * 100 : 0;
        
        // OEE
        double oeePct = availabilityPct * performancePct * qualityPct / 10000;
        
        // Determine pass/fail
        double metricToCheck = switch (satAppliesTo) {
            case "AVAILABILITY" -> availabilityPct;
            case "QUALITY" -> qualityPct;
            case "OEE" -> oeePct;
            default -> availabilityPct;
        };
        
        String result = metricToCheck >= satThresholdPct ? "PASS" : "FAIL";
        
        // Create evaluation record
        SatEvaluation evaluation = new SatEvaluation();
        evaluation.setPeriodFrom(from);
        evaluation.setPeriodTo(to);
        evaluation.setThresholdPct(satThresholdPct);
        evaluation.setAppliesTo(satAppliesTo);
        evaluation.setWarmupExcludedMinutes(warmupExcludeMinutes);
        evaluation.setExcludeCategories(excludeCategories.toArray(new String[0]));
        evaluation.setTotalTimeSeconds((int) totalSeconds);
        evaluation.setAvailableTimeSeconds((int) availableSeconds);
        evaluation.setPerformanceTimeSeconds((int) productionSeconds);
        evaluation.setQualityUnitsProduced(goodUnitsProduced);
        evaluation.setTotalUnitsProduced(totalUnitsProduced);
        evaluation.setAvailabilityPct(availabilityPct);
        evaluation.setPerformancePct(performancePct);
        evaluation.setQualityPct(qualityPct);
        evaluation.setOeePct(oeePct);
        evaluation.setResult(result);
        evaluation.setEvaluatedBy(evaluatedBy);
        
        satRepository.save(evaluation);
        
        log.info("SAT Evaluation: {} - A:{}% P:{}% Q:{}% OEE:{}% (judged on {} vs {}%)",
            result,
            String.format("%.1f", availabilityPct),
            String.format("%.1f", performancePct),
            String.format("%.1f", qualityPct),
            String.format("%.1f", oeePct),
            satAppliesTo, satThresholdPct);
        
        return evaluation;
    }
    
    private long calculateProductionTime(List<CartridgeUnit> units) {
        if (units.isEmpty()) return 0;
        
        // Group by consecutive production runs
        units.sort(Comparator.comparing(CartridgeUnit::getStartedAt));
        
        long totalProductionSeconds = 0;
        Instant runStart = null;
        Instant lastCompleted = null;
        
        for (CartridgeUnit unit : units) {
            if (runStart == null) {
                runStart = unit.getStartedAt();
            }
            
            if (lastCompleted != null) {
                // Check for gap > 1 minute (production stop)
                if (Duration.between(lastCompleted, unit.getStartedAt()).toMinutes() > 1) {
                    // End of run
                    totalProductionSeconds += Duration.between(runStart, lastCompleted).getSeconds();
                    runStart = unit.getStartedAt();
                }
            }
            
            lastCompleted = unit.getCompletedAt();
        }
        
        // Add final run
        if (runStart != null && lastCompleted != null) {
            totalProductionSeconds += Duration.between(runStart, lastCompleted).getSeconds();
        }
        
        return totalProductionSeconds;
    }
    
    public ChannelSpcData calculateSpc(int channel, int hours) {
        Instant now = Instant.now();
        return calculateSpc(channel, now.minus(Duration.ofHours(hours)), now);
    }

    /**
     * Control-chart statistics for one channel over an explicit window.
     *
     * The explicit-window form is the primitive; the "last N hours" form is a
     * convenience over it. Callers that also render the underlying series must
     * use this one, otherwise the limits are computed over a slightly different
     * window than the points drawn against them.
     */
    public ChannelSpcData calculateSpc(int channel, Instant from, Instant to) {
        List<DispenseMeasurement> measurements = dispenseRepository
            .findByChannelAndPeriod(channel, from, to);

        // Rows whose pump volume never arrived carry no signal for a control
        // chart; including them as 0.0 would drag the mean and fabricate an
        // out-of-control point.
        double[] pumpValues = measurements.stream()
            .map(DispenseMeasurement::getPumpMl)
            .filter(Objects::nonNull)
            .mapToDouble(Double::doubleValue)
            .toArray();

        if (pumpValues.length == 0) {
            return new ChannelSpcData(channel, 0, 0, 0, 0, 0, List.of(), 0);
        }
        
        double mean = Arrays.stream(pumpValues).average().orElse(0);
        double stdDev = calculateStdDev(pumpValues, mean);
        
        // Calculate control limits (3-sigma)
        double ucl = mean + 3 * stdDev;
        double lcl = mean - 3 * stdDev;
        
        // Detect out of control points
        List<Integer> oocIndices = new ArrayList<>();
        for (int i = 0; i < pumpValues.length; i++) {
            if (pumpValues[i] > ucl || pumpValues[i] < lcl) {
                oocIndices.add(i);
            }
        }
        
        // Check for drift using linear regression
        double drift = calculateDrift(pumpValues);
        
        return new ChannelSpcData(
            channel,
            mean,
            stdDev,
            ucl,
            lcl,
            pumpValues.length,
            oocIndices,
            drift
        );
    }
    
    public Map<String, Object> performChannelAnova(int hours) {
        Instant since = Instant.now().minus(Duration.ofHours(hours));
        Map<Integer, List<Double>> channelData = new HashMap<>();
        
        for (int ch = 1; ch <= 5; ch++) {
            List<DispenseMeasurement> measurements = dispenseRepository
                .findByChannelAndPeriod(ch, since, Instant.now());
            
            List<Double> values = measurements.stream()
                .map(DispenseMeasurement::getPumpMl)
                .filter(Objects::nonNull)
                .collect(Collectors.toList());

            channelData.put(ch, values);
        }
        
        // Calculate ANOVA F-statistic
        double grandMean = channelData.values().stream()
            .flatMap(List::stream)
            .mapToDouble(Double::doubleValue)
            .average()
            .orElse(0);
        
        // Between-group variance
        double ssb = 0;
        int totalN = 0;
        for (List<Double> values : channelData.values()) {
            if (!values.isEmpty()) {
                double channelMean = values.stream()
                    .mapToDouble(Double::doubleValue)
                    .average()
                    .orElse(0);
                ssb += values.size() * Math.pow(channelMean - grandMean, 2);
                totalN += values.size();
            }
        }
        
        // Within-group variance
        double ssw = 0;
        for (List<Double> values : channelData.values()) {
            double channelMean = values.stream()
                .mapToDouble(Double::doubleValue)
                .average()
                .orElse(0);
            
            for (Double value : values) {
                ssw += Math.pow(value - channelMean, 2);
            }
        }
        
        int dfb = channelData.size() - 1;
        int dfw = totalN - channelData.size();

        // Critical value for α=0.05, df=(4, large)
        double fCritical = 2.37;

        // Not enough samples to partition variance at all. Report that plainly
        // instead of an Infinity or NaN F-statistic: a nonsense number here
        // would read on the dashboard as "the channels differ significantly",
        // which is the opposite of what no data means.
        boolean computable = dfb > 0 && dfw > 0 && ssw > 0;
        double fStat = computable ? (ssb / dfb) / (ssw / dfw) : 0.0;
        boolean significant = computable && fStat > fCritical;

        return Map.of(
            "f_statistic", fStat,
            "f_critical", fCritical,
            "significant", significant,
            "computable", computable,
            "sample_count", totalN,
            "grand_mean", grandMean,
            "channel_means", channelData.entrySet().stream()
                .collect(Collectors.toMap(
                    Map.Entry::getKey,
                    e -> e.getValue().stream()
                        .mapToDouble(Double::doubleValue)
                        .average()
                        .orElse(0)
                ))
        );
    }
    
    private double calculateStdDev(double[] values, double mean) {
        if (values.length < 2) return 0;
        
        double sum = 0;
        for (double value : values) {
            sum += Math.pow(value - mean, 2);
        }
        
        return Math.sqrt(sum / (values.length - 1));
    }
    
    private double calculateDrift(double[] values) {
        if (values.length < 2) return 0;
        
        // Simple linear regression
        double n = values.length;
        double sumX = 0, sumY = 0, sumXY = 0, sumX2 = 0;
        
        for (int i = 0; i < values.length; i++) {
            sumX += i;
            sumY += values[i];
            sumXY += i * values[i];
            sumX2 += i * i;
        }
        
        double slope = (n * sumXY - sumX * sumY) / (n * sumX2 - sumX * sumX);
        return slope;
    }
    
    public record ChannelSpcData(
        int channel,
        double mean,
        double stdDev,
        double ucl,
        double lcl,
        int sampleCount,
        List<Integer> oocIndices,
        double drift
    ) {}
}