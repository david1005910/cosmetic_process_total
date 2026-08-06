package kr.bruin.vstar.mes.service;

import kr.bruin.vstar.mes.domain.DispenseMeasurement;
import kr.bruin.vstar.mes.repository.DispenseMeasurementRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.stream.Collectors;

/**
 * Statistical process control over ST05 dispense volume.
 *
 * Constitution VI is the shape of this whole class: the five ST05 channels are
 * never pooled into one chart. Each has its own pump, nozzle and tubing and so
 * its own characteristic offset; pooling folds a single-channel drift into
 * common-cause spread, where it stops being visible. Every response here is
 * therefore keyed by channel, and the only cross-channel statistic is an ANOVA
 * that exists precisely to ask whether the channels differ.
 *
 * All arithmetic is delegated to {@link SatAndSpcService}; this class adapts it
 * to the shapes the API contract asks for and adds the two rule sets that
 * operate on a chart rather than on a single point.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class SPCService {

    private static final int CHANNEL_COUNT = 5;

    private final SatAndSpcService satAndSpcService;
    private final DispenseMeasurementRepository dispenseRepository;

    /**
     * Per-channel control chart data for the window.
     *
     * @param metric currently only dispense volume is charted; other metrics
     *               return an empty channel set rather than silently charting
     *               the wrong series.
     */
    public Map<String, Object> calculateSPC(String metric, Instant startTime, Instant endTime) {
        String resolved = resolveMetric(metric);
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("metric", resolved);
        response.put("from", startTime);
        response.put("to", endTime);

        if (!"dispense".equals(resolved)) {
            log.warn("SPC requested for unsupported metric '{}'; only 'dispense' is charted", metric);
            response.put("channels", List.of());
            response.put("supported", false);
            return response;
        }

        List<Map<String, Object>> channels = new ArrayList<>();
        for (int channel = 1; channel <= CHANNEL_COUNT; channel++) {
            channels.add(chartForChannel(channel, startTime, endTime));
        }

        response.put("channels", channels);
        response.put("supported", true);
        response.put("anova", satAndSpcService.performChannelAnova(hoursBetween(startTime, endTime)));
        return response;
    }

    /**
     * Western Electric runs rules.
     *
     * Rule 1 (one point beyond 3σ) is the only one a single reading can trip;
     * rules 2, 5 and 6 look at consecutive points and are what catch a slow
     * drift while every individual point is still inside the limits. That is the
     * failure mode this line actually has — a channel walking off target over an
     * hour — so a chart that only implements rule 1 would miss it entirely.
     */
    public List<Map<String, Object>> detectWesternElectricViolations(String metric,
                                                                     Instant startTime,
                                                                     Instant endTime) {
        if (!"dispense".equals(resolveMetric(metric))) {
            return List.of();
        }

        List<Map<String, Object>> violations = new ArrayList<>();

        for (int channel = 1; channel <= CHANNEL_COUNT; channel++) {
            double[] values = pumpValues(channel, startTime, endTime);
            if (values.length < 2) {
                continue;
            }

            double mean = Arrays.stream(values).average().orElse(0);
            double sigma = stdDev(values, mean);
            if (sigma <= 0) {
                continue;
            }

            for (int i = 0; i < values.length; i++) {
                double z = (values[i] - mean) / sigma;

                if (Math.abs(z) > 3) {
                    violations.add(violation(channel, i, values[i], 1,
                        "One point beyond 3 sigma"));
                }
                if (i >= 1 && countBeyond(values, mean, sigma, i, 3, 2, 2) >= 2) {
                    violations.add(violation(channel, i, values[i], 2,
                        "2 of 3 consecutive points beyond 2 sigma on the same side"));
                }
                if (i >= 4 && sameSideRun(values, mean, i, 5)) {
                    violations.add(violation(channel, i, values[i], 5,
                        "5 consecutive points on the same side of centre"));
                }
                if (i >= 5 && monotonicRun(values, i, 6)) {
                    violations.add(violation(channel, i, values[i], 6,
                        "6 consecutive points trending in one direction"));
                }
            }
        }

        return violations;
    }

    /**
     * Process capability against a caller-supplied specification.
     *
     * Cp describes spread alone; Cpk also accounts for how far off centre the
     * process sits. Both are reported per channel — a pooled Cpk would flatter a
     * line whose channels are individually capable but mutually offset.
     */
    public Map<String, Object> calculateProcessCapability(String metric,
                                                          double usl,
                                                          double lsl,
                                                          Instant startTime,
                                                          Instant endTime) {
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("metric", resolveMetric(metric));
        response.put("usl", usl);
        response.put("lsl", lsl);
        response.put("from", startTime);
        response.put("to", endTime);

        if (usl <= lsl) {
            response.put("channels", List.of());
            response.put("error", "usl must be greater than lsl");
            return response;
        }

        List<Map<String, Object>> channels = new ArrayList<>();
        for (int channel = 1; channel <= CHANNEL_COUNT; channel++) {
            double[] values = pumpValues(channel, startTime, endTime);
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("channel", channel);
            entry.put("sampleCount", values.length);

            if (values.length < 2) {
                entry.put("cp", null);
                entry.put("cpk", null);
                entry.put("capable", false);
                entry.put("confidence", "low");
                channels.add(entry);
                continue;
            }

            double mean = Arrays.stream(values).average().orElse(0);
            double sigma = stdDev(values, mean);
            entry.put("mean", mean);
            entry.put("stdDev", sigma);

            if (sigma <= 0) {
                entry.put("cp", null);
                entry.put("cpk", null);
                entry.put("capable", false);
                entry.put("confidence", "low");
                channels.add(entry);
                continue;
            }

            double cp = (usl - lsl) / (6 * sigma);
            double cpk = Math.min((usl - mean) / (3 * sigma), (mean - lsl) / (3 * sigma));
            entry.put("cp", cp);
            entry.put("cpk", cpk);
            entry.put("capable", cpk >= 1.33);
            // Below ~30 samples the sigma estimate is too soft to lean on.
            entry.put("confidence", values.length >= 30 ? "high" : "low");
            channels.add(entry);
        }

        response.put("channels", channels);
        return response;
    }

    /** Per-channel chart used by both the dashboard and AC-8. */
    public Map<String, Object> dispenseChart(int hours) {
        Instant to = Instant.now();
        Instant from = to.minus(Duration.ofHours(Math.max(1, hours)));
        return calculateSPC("dispense", from, to);
    }

    // ------------------------------------------------------------------

    private Map<String, Object> chartForChannel(int channel, Instant from, Instant to) {
        SatAndSpcService.ChannelSpcData data = satAndSpcService.calculateSpc(channel, from, to);

        List<Double> series = dispenseRepository.findByChannelAndPeriod(channel, from, to).stream()
            .map(DispenseMeasurement::getPumpMl)
            .filter(Objects::nonNull)
            .collect(Collectors.toList());

        Map<String, Object> entry = new LinkedHashMap<>();
        entry.put("channel", data.channel());
        entry.put("mean", data.mean());
        entry.put("stdDev", data.stdDev());
        entry.put("ucl", data.ucl());
        entry.put("lcl", data.lcl());
        entry.put("sampleCount", data.sampleCount());
        entry.put("outOfControlIndices", data.oocIndices());
        entry.put("driftPerSample", data.drift());
        entry.put("series", series);
        return entry;
    }

    private double[] pumpValues(int channel, Instant from, Instant to) {
        return dispenseRepository.findByChannelAndPeriod(channel, from, to).stream()
            .map(DispenseMeasurement::getPumpMl)
            .filter(Objects::nonNull)
            .mapToDouble(Double::doubleValue)
            .toArray();
    }

    private Map<String, Object> violation(int channel, int index, double value, int rule, String description) {
        Map<String, Object> v = new LinkedHashMap<>();
        v.put("channel", channel);
        v.put("index", index);
        v.put("value", value);
        v.put("rule", rule);
        v.put("description", description);
        return v;
    }

    /** Counts, within the last {@code window} points ending at {@code end}, those beyond k sigma on one side. */
    private int countBeyond(double[] values, double mean, double sigma, int end,
                            int window, int k, int required) {
        int start = Math.max(0, end - window + 1);
        int above = 0;
        int below = 0;
        for (int i = start; i <= end; i++) {
            double z = (values[i] - mean) / sigma;
            if (z > k) {
                above++;
            } else if (z < -k) {
                below++;
            }
        }
        return Math.max(above, below) >= required ? Math.max(above, below) : 0;
    }

    private boolean sameSideRun(double[] values, double mean, int end, int run) {
        if (end < run - 1) {
            return false;
        }
        boolean above = values[end] > mean;
        for (int i = end - run + 1; i <= end; i++) {
            if ((values[i] > mean) != above || values[i] == mean) {
                return false;
            }
        }
        return true;
    }

    private boolean monotonicRun(double[] values, int end, int run) {
        if (end < run - 1) {
            return false;
        }
        boolean increasing = true;
        boolean decreasing = true;
        for (int i = end - run + 2; i <= end; i++) {
            if (values[i] <= values[i - 1]) {
                increasing = false;
            }
            if (values[i] >= values[i - 1]) {
                decreasing = false;
            }
        }
        return increasing || decreasing;
    }

    private double stdDev(double[] values, double mean) {
        if (values.length < 2) {
            return 0;
        }
        double sum = 0;
        for (double v : values) {
            sum += Math.pow(v - mean, 2);
        }
        return Math.sqrt(sum / (values.length - 1));
    }

    private int hoursBetween(Instant from, Instant to) {
        long hours = Duration.between(from, to).toHours();
        return (int) Math.max(1, hours);
    }

    private String resolveMetric(String metric) {
        if (metric == null || metric.isBlank()) {
            return "dispense";
        }
        String m = metric.trim().toLowerCase();
        if (m.startsWith("dispense") || m.startsWith("pump") || m.startsWith("volume")) {
            return "dispense";
        }
        return m;
    }
}
