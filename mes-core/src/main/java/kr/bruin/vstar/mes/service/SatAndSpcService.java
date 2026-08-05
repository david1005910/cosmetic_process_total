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
            .mapToLong(ProductionEvent::getDurationSeconds)
            .sum();
        
        long availableSeconds = totalSeconds - excludedSeconds;
        
        // Get production data
        List<CartridgeUnit> units = unitRepository.findByPeriod(effectiveFrom, to);
        
        int totalUnitsProduced = units.size();
        int goodUnitsProduced = (int) units.stream()
            .filter(u -> "PASSED".equals(u.getQualityStatus()))
            .count();
        
        // Calculate actual production time
        long productionSeconds = calculateProductionTime(units);
        
        // Calculate metrics
        double availabilityPct = (double) productionSeconds / availableSeconds * 100;
        
        // Performance based on takt time
        double targetUnits = availableSeconds / 5.4; // 5.4s target takt
        double performancePct = Math.min(100.0, totalUnitsProduced / targetUnits * 100);
        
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
        
        log.info("SAT Evaluation: {} - A:{:.1f}% P:{:.1f}% Q:{:.1f}% OEE:{:.1f}%",
            result, availabilityPct, performancePct, qualityPct, oeePct);
        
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
        Instant since = Instant.now().minus(Duration.ofHours(hours));
        
        List<DispenseMeasurement> measurements = dispenseRepository
            .findByChannelAndPeriod(channel, since, Instant.now());
        
        if (measurements.isEmpty()) {
            return new ChannelSpcData(channel, 0, 0, 0, 0, 0, List.of());
        }
        
        // Calculate statistics
        double[] pumpValues = measurements.stream()
            .mapToDouble(DispenseMeasurement::getPumpMl)
            .toArray();
        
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
            measurements.size(),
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
        
        double msb = ssb / dfb;
        double msw = ssw / dfw;
        double fStat = msb / msw;
        
        // Critical value for α=0.05, df=(4, large)
        double fCritical = 2.37;
        boolean significant = fStat > fCritical;
        
        return Map.of(
            "f_statistic", fStat,
            "f_critical", fCritical,
            "significant", significant,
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