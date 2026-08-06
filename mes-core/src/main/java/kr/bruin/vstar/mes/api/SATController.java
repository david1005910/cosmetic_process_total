package kr.bruin.vstar.mes.api;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import kr.bruin.vstar.mes.service.SATService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.Map;

@RestController
@RequestMapping("/api/v1/sat")
@Tag(name = "SAT", description = "Site Acceptance Test Report API")
public class SATController {

    @Autowired
    private SATService satService;

    /**
     * Evaluate an explicit period and persist the judgment.
     *
     * The period comes from the request rather than from the clock so that the
     * same window can be re-evaluated and produce the same answer — AC-9 checks
     * this by calling twice and diffing everything but the evaluation id and
     * timestamp.
     */
    @Operation(summary = "Evaluate SAT for an explicit period",
               description = "Persists an immutable judgment snapshot recording the settings used")
    @PostMapping("/evaluate")
    public Map<String, Object> evaluate(@RequestBody SatEvaluateRequest request) {
        Instant from = Instant.parse(request.getFrom());
        Instant to = Instant.parse(request.getTo());
        String evaluatedBy = request.getEvaluatedBy() == null ? "api" : request.getEvaluatedBy();

        return satService.generateSATReport(from, to, evaluatedBy);
    }

    @Operation(summary = "Get SAT report")
    @GetMapping
    public Map<String, Object> getSATReport(
            @RequestParam(defaultValue = "current") String type) {
        
        Instant endTime = Instant.now();
        Instant startTime;
        
        switch (type) {
            case "daily":
                startTime = LocalDate.now()
                    .atStartOfDay(ZoneId.systemDefault())
                    .toInstant();
                break;
            case "weekly":
                startTime = LocalDate.now()
                    .minusDays(7)
                    .atStartOfDay(ZoneId.systemDefault())
                    .toInstant();
                break;
            case "current":
            default:
                startTime = endTime.minusSeconds(8 * 3600); // Last 8 hours
                break;
        }
        
        return satService.generateSATReport(startTime, endTime);
    }

    @Operation(summary = "Download SAT report as PDF")
    @GetMapping("/pdf")
    public ResponseEntity<byte[]> downloadSATReport(
            @RequestParam(defaultValue = "current") String type) {
        
        Map<String, Object> reportData = getSATReport(type);
        byte[] pdfBytes = satService.generatePDFReport(reportData);
        
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_PDF);
        headers.setContentDispositionFormData("attachment", 
            String.format("SAT_Report_%s_%s.pdf", type, Instant.now().toString()));
        
        return ResponseEntity.ok()
            .headers(headers)
            .body(pdfBytes);
    }

    @Operation(summary = "Get historical SAT trends")
    @GetMapping("/trends")
    public Map<String, Object> getSATTrends(
            @RequestParam(defaultValue = "30d") String period) {
        
        int days = switch (period) {
            case "7d" -> 7;
            case "30d" -> 30;
            case "90d" -> 90;
            default -> 30;
        };
        
        return satService.getSATTrends(days);
    }

    @Operation(summary = "Update SAT threshold configuration")
    @PostMapping("/config")
    public Map<String, Object> updateSATConfig(
            @RequestBody Map<String, Object> config) {
        
        double threshold = ((Number) config.get("threshold")).doubleValue();
        String appliesTo = (String) config.get("appliesTo");
        int warmupMinutes = ((Number) config.get("warmupMinutes")).intValue();
        
        satService.updateConfiguration(threshold, appliesTo, warmupMinutes);

        return Map.of(
            "status", "updated",
            "threshold", threshold,
            "appliesTo", appliesTo,
            "warmupMinutes", warmupMinutes
        );
    }

    /** Request body for {@code POST /api/v1/sat/evaluate}. */
    public static class SatEvaluateRequest {
        private String from;
        private String to;
        private String evaluatedBy;

        public String getFrom() { return from; }
        public void setFrom(String from) { this.from = from; }

        public String getTo() { return to; }
        public void setTo(String to) { this.to = to; }

        public String getEvaluatedBy() { return evaluatedBy; }
        public void setEvaluatedBy(String evaluatedBy) { this.evaluatedBy = evaluatedBy; }
    }
}