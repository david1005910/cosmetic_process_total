package kr.bruin.vstar.mes.api;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import io.swagger.v3.oas.annotations.tags.Tag;
import kr.bruin.vstar.mes.domain.CartridgeUnit;
import kr.bruin.vstar.mes.repository.CartridgeUnitRepository;
import kr.bruin.vstar.mes.service.TraceabilityService;
import lombok.RequiredArgsConstructor;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Cartridge unit lookups.
 *
 * Addressed by unit_id — the PLC-assigned identity that follows the individual
 * cartridge through every station and into a blister pocket. There is no
 * separate serial number, and the genealogy is the four material lots bound at
 * the stations the unit passed, not a flat set of component ids.
 */
@RestController
@RequestMapping("/api/v1/units")
@RequiredArgsConstructor
@Tag(name = "Units", description = "Cartridge unit management API")
public class UnitController {

    private final CartridgeUnitRepository unitRepository;
    private final TraceabilityService traceabilityService;

    @Operation(summary = "Get unit by unit id")
    @ApiResponses(value = {
        @ApiResponse(responseCode = "200", description = "Unit found",
            content = @Content(mediaType = "application/json", schema = @Schema(implementation = CartridgeUnit.class))),
        @ApiResponse(responseCode = "404", description = "Unit not found")
    })
    @GetMapping("/{unitId}")
    public ResponseEntity<CartridgeUnit> getUnit(
            @Parameter(description = "PLC-assigned unit id") @PathVariable String unitId) {
        return unitRepository.findByUnitId(unitId)
            .map(ResponseEntity::ok)
            .orElse(ResponseEntity.notFound().build());
    }

    @Operation(summary = "Get units by state",
               description = "CREATED, INSERTED, PLASMA_TREATED, DISPENSED, CAPPED, COMPLETED or REJECTED")
    @GetMapping("/state/{state}")
    public List<CartridgeUnit> getUnitsByState(
            @Parameter(description = "Assembly state") @PathVariable String state) {
        return unitRepository.findByState(state);
    }

    @Operation(summary = "Get units started within a date range")
    @GetMapping("/range")
    public List<CartridgeUnit> getUnitsByDateRange(
            @Parameter(description = "Start instant, ISO-8601")
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) Instant startDate,
            @Parameter(description = "End instant, ISO-8601")
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) Instant endDate) {
        return unitRepository.findByPeriod(startDate, endDate);
    }

    @Operation(summary = "Get unit genealogy",
               description = "Body, vessel, cap and solution lots plus recipe version, station "
                           + "measurements and blister position")
    @ApiResponses(value = {
        @ApiResponse(responseCode = "200", description = "Genealogy resolved"),
        @ApiResponse(responseCode = "404", description = "Unit not found")
    })
    @GetMapping("/{unitId}/genealogy")
    public ResponseEntity<Map<String, Object>> getUnitGenealogy(
            @Parameter(description = "PLC-assigned unit id") @PathVariable String unitId) {
        Map<String, Object> genealogy = traceabilityService.getCompleteGenealogy(unitId);
        return genealogy == null
            ? ResponseEntity.notFound().build()
            : ResponseEntity.ok(genealogy);
    }

    @Operation(summary = "Get production statistics for a period")
    @GetMapping("/stats")
    public ResponseEntity<Map<String, Object>> getProductionStats(
            @Parameter(description = "Start instant, ISO-8601")
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) Instant startDate,
            @Parameter(description = "End instant, ISO-8601")
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) Instant endDate) {

        long total = orZero(unitRepository.countTotalUnits(startDate, endDate));
        long passed = orZero(unitRepository.countPassedUnits(startDate, endDate));

        Map<String, Object> stats = new LinkedHashMap<>();
        stats.put("startDate", startDate);
        stats.put("endDate", endDate);
        stats.put("total", total);
        stats.put("passed", passed);
        // Everything not yet passed is "not passed" — units still in flight are
        // included, so this is not the same as a reject count and is not labelled
        // as one.
        stats.put("notPassed", total - passed);
        stats.put("yieldPct", total > 0 ? (double) passed / total * 100 : 0.0);
        return ResponseEntity.ok(stats);
    }

    private long orZero(Long value) {
        return value == null ? 0L : value;
    }
}
