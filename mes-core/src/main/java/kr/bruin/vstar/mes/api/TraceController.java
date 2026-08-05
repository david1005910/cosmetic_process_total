package kr.bruin.vstar.mes.api;

import kr.bruin.vstar.mes.domain.CartridgeUnit;
import kr.bruin.vstar.mes.service.TraceabilityService;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/v1/trace")
@RequiredArgsConstructor
@CrossOrigin(origins = "*")
public class TraceController {
    
    private final TraceabilityService traceabilityService;
    
    @GetMapping("/unit/{unitId}")
    public ResponseEntity<Map<String, Object>> traceByUnit(@PathVariable String unitId) {
        Map<String, Object> trace = traceabilityService.traceUnit(unitId);
        if (trace == null) {
            return ResponseEntity.notFound().build();
        }
        return ResponseEntity.ok(trace);
    }
    
    @GetMapping("/lot/{lotNo}")
    public ResponseEntity<Map<String, Object>> traceByLot(@PathVariable String lotNo) {
        Map<String, Object> trace = traceabilityService.traceLot(lotNo);
        return ResponseEntity.ok(trace);
    }
    
    @GetMapping("/blister/{packId}")
    public ResponseEntity<List<CartridgeUnit>> traceByBlisterPack(@PathVariable String packId) {
        List<CartridgeUnit> units = traceabilityService.traceBlisterPack(packId);
        return ResponseEntity.ok(units);
    }
    
    @PostMapping("/search")
    public ResponseEntity<Map<String, Object>> search(@RequestBody TraceSearchRequest request) {
        Map<String, Object> results = traceabilityService.search(
            request.getStartDate(),
            request.getEndDate(),
            request.getLotNo(),
            request.getQualityStatus()
        );
        return ResponseEntity.ok(results);
    }
    
    @GetMapping("/genealogy/{unitId}")
    public ResponseEntity<Map<String, Object>> getGenealogy(@PathVariable String unitId) {
        Map<String, Object> genealogy = traceabilityService.getCompleteGenealogy(unitId);
        if (genealogy == null) {
            return ResponseEntity.notFound().build();
        }
        return ResponseEntity.ok(genealogy);
    }
}

class TraceSearchRequest {
    private String startDate;
    private String endDate;
    private String lotNo;
    private String qualityStatus;
    
    // Getters and setters
    public String getStartDate() { return startDate; }
    public void setStartDate(String startDate) { this.startDate = startDate; }
    public String getEndDate() { return endDate; }
    public void setEndDate(String endDate) { this.endDate = endDate; }
    public String getLotNo() { return lotNo; }
    public void setLotNo(String lotNo) { this.lotNo = lotNo; }
    public String getQualityStatus() { return qualityStatus; }
    public void setQualityStatus(String qualityStatus) { this.qualityStatus = qualityStatus; }
}