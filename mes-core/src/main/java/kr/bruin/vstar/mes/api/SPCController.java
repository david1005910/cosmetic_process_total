package kr.bruin.vstar.mes.api;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import kr.bruin.vstar.mes.service.SPCService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.bind.annotation.*;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.*;

@RestController
@RequestMapping("/api/v1/spc")
@Tag(name = "SPC", description = "Statistical Process Control API")
public class SPCController {

    @Autowired
    private SPCService spcService;

    @Operation(summary = "Get SPC data for a metric")
    @GetMapping
    public Map<String, Object> getSPCData(
            @RequestParam String metric,
            @RequestParam(defaultValue = "8h") String range) {

        Instant endTime = Instant.now();
        Instant startTime = calculateStartTime(endTime, range);

        return spcService.calculateSPC(metric, startTime, endTime);
    }

    /**
     * Per-channel dispense control charts.
     *
     * The five ST05 channels come back independently — never pooled into a
     * single chart (Constitution VI). AC-8 checks exactly this by asserting the
     * response carries channels 1 through 5.
     */
    @Operation(summary = "Get per-channel dispense control charts",
               description = "Returns the five ST05 channels independently, plus a cross-channel ANOVA")
    @GetMapping("/dispense")
    public Map<String, Object> getDispenseSPC(
            @RequestParam(defaultValue = "8") int hours) {
        return spcService.dispenseChart(hours);
    }

    @Operation(summary = "Get Western Electric rule violations")
    @GetMapping("/violations")
    public List<Map<String, Object>> getViolations(
            @RequestParam String metric,
            @RequestParam(defaultValue = "24h") String range) {
        
        Instant endTime = Instant.now();
        Instant startTime = calculateStartTime(endTime, range);
        
        return spcService.detectWesternElectricViolations(metric, startTime, endTime);
    }

    @Operation(summary = "Get process capability indices")
    @GetMapping("/capability")
    public Map<String, Object> getProcessCapability(
            @RequestParam String metric,
            @RequestParam double usl,
            @RequestParam double lsl,
            @RequestParam(defaultValue = "7d") String range) {
        
        Instant endTime = Instant.now();
        Instant startTime = calculateStartTime(endTime, range);
        
        return spcService.calculateProcessCapability(metric, usl, lsl, startTime, endTime);
    }

    private Instant calculateStartTime(Instant endTime, String range) {
        return switch (range) {
            case "1h" -> endTime.minus(1, ChronoUnit.HOURS);
            case "8h" -> endTime.minus(8, ChronoUnit.HOURS);
            case "24h" -> endTime.minus(24, ChronoUnit.HOURS);
            case "7d" -> endTime.minus(7, ChronoUnit.DAYS);
            case "30d" -> endTime.minus(30, ChronoUnit.DAYS);
            default -> endTime.minus(8, ChronoUnit.HOURS);
        };
    }
}