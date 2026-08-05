package kr.bruin.vstar.mes.ingest;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import kr.bruin.vstar.mes.domain.Entities.*;
import kr.bruin.vstar.mes.domain.UnitStateMachine;
import kr.bruin.vstar.mes.repo.Repositories.*;
import kr.bruin.vstar.mes.service.PlasmaWettabilityService;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.kafka.support.Acknowledgment;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.Optional;

/**
 * 개체 조립 — 이 시스템의 심장.
 *
 * Edge Gateway가 인덱스 트리거 시점에 찍은 스냅샷을 받아 개체 엔티티로 조립한다.
 *
 * 처리 순서가 중요하다:
 *   1. 개체 생성/조회
 *   2. 자재 로트 바인딩 (ST01, ST02, ST06, ST05 시점의 활성 로트)
 *   3. 플라즈마 이력 저장 (dose 계산)
 *   4. ★ 분주 계측 저장 **전에** 젖음성 annotate 호출
 *   5. 캡핑, 스테이션 이벤트
 *   6. ST07 도달 시 블리스터 바인딩
 *
 * 4번 순서가 뒤바뀌면 젖음성 필드가 전부 NULL이 되고, P3 모델과 AC-4가
 * 통째로 무너진다. 이 클래스에서 가장 자주 깨지는 지점이다.
 *
 * 멱등성: (unit_id, station) 유니크 제약으로 Kafka 재전송을 무해화한다.
 * 스필 버퍼가 파일 단위 재시도를 하므로 중복 전송은 정상 동작이다.
 */
@Service
public class UnitAssembler {

    private static final Logger log = LoggerFactory.getLogger(UnitAssembler.class);

    private final ObjectMapper mapper = new ObjectMapper();

    private final CartridgeUnitRepo units;
    private final MaterialLotRepo lots;
    private final StationEventRepo events;
    private final PlasmaTreatmentRepo plasma;
    private final DispenseRepo dispense;
    private final CappingRepo capping;
    private final RecipeRepo recipes;
    private final GenealogyBinder genealogy;
    private final PlasmaWettabilityService wettability;

    public UnitAssembler(CartridgeUnitRepo units, MaterialLotRepo lots,
                         StationEventRepo events, PlasmaTreatmentRepo plasma,
                         DispenseRepo dispense, CappingRepo capping,
                         RecipeRepo recipes, GenealogyBinder genealogy,
                         PlasmaWettabilityService wettability) {
        this.units = units; this.lots = lots; this.events = events;
        this.plasma = plasma; this.dispense = dispense; this.capping = capping;
        this.recipes = recipes; this.genealogy = genealogy; this.wettability = wettability;
    }

    @KafkaListener(topics = "vstar.unit.snapshot", groupId = "vstar-mes-core")
    @Transactional
    public void onSnapshot(ConsumerRecord<String, String> rec, Acknowledgment ack) {
        try {
            JsonNode root = mapper.readTree(rec.value());
            String unitId = root.path("unitId").asText();
            Instant ts = Instant.ofEpochMilli(root.path("ts").asLong());
            JsonNode stations = root.path("stations");

            CartridgeUnit unit = units.findById(unitId)
                    .orElseGet(() -> createUnit(unitId, ts));

            // 스테이션별 처리. 스냅샷에 여러 스테이션이 동시에 담기는 것이 정상이다.
            if (stations.has("ST01")) handleSt01(unit, stations.get("ST01"), ts);
            if (stations.has("ST02")) handleSt02(unit, stations.get("ST02"), ts);
            if (stations.has("ST03")) handleSt03(unit, stations.get("ST03"), ts);
            if (stations.has("ST04")) handleSt04(unit, stations.get("ST04"), ts);
            if (stations.has("ST05")) handleSt05(unit, stations.get("ST05"), ts);
            if (stations.has("ST06")) handleSt06(unit, stations.get("ST06"), ts);
            if (stations.has("ST07")) handleSt07(unit, stations.get("ST07"), ts);

            units.save(unit);
            ack.acknowledge();

        } catch (Exception e) {
            log.error("개체 조립 실패 offset={} — 재처리 대상", rec.offset(), e);
            // ack 하지 않는다. 재시도 후에도 실패하면 DLQ로 보내야 하지만,
            // 계측 손실을 막는 것이 우선이므로 여기서 삼키지 않는다.
            throw new IllegalStateException("개체 조립 실패", e);
        }
    }

    private CartridgeUnit createUnit(String unitId, Instant ts) {
        CartridgeUnit u = new CartridgeUnit();
        u.unitId = unitId;
        u.state = UnitState.CREATED;
        u.startedAt = ts;
        u.recipeId = genealogy.currentRecipeId();
        return u;
    }

    // ───────────────────────── ST01 ─────────────────────────

    private void handleSt01(CartridgeUnit u, JsonNode n, Instant ts) {
        if (u.bodyLot == null) u.bodyLot = genealogy.activeLot(MaterialType.BODY);
        recordEvent(u, "ST01", ts, true, null, null);
    }

    // ───────────────────────── ST02 ─────────────────────────

    private void handleSt02(CartridgeUnit u, JsonNode n, Instant ts) {
        if (u.vesselLot == null) u.vesselLot = genealogy.activeLot(MaterialType.VESSEL);

        Integer ngCode = n.hasNonNull("NgCode") ? n.get("NgCode").asInt() : 0;
        boolean ok = ngCode == 0 && n.path("AssyOk").asDouble(1) > 0;

        recordEvent(u, "ST02", ts, ok, ngCode,
                n.hasNonNull("CycleTimeMs") ? n.get("CycleTimeMs").asInt() : null);

        if (!ok) {
            reject(u, "ST02", ngCode);
        } else {
            UnitStateMachine.transition(u, UnitState.VESSEL_ASSEMBLED);
        }
    }

    private void handleSt03(CartridgeUnit u, JsonNode n, Instant ts) {
        recordEvent(u, "ST03", ts, true, null,
                n.hasNonNull("CycleTimeMs") ? n.get("CycleTimeMs").asInt() : null);
        UnitStateMachine.transition(u, UnitState.TRANSFERRED);
    }

    // ───────────────────────── ST04 플라즈마 ─────────────────────────

    private void handleSt04(CartridgeUnit u, JsonNode n, Instant ts) {
        if (plasma.findByUnitUnitId(u.unitId).isPresent()) return;   // 멱등

        PlasmaTreatment p = new PlasmaTreatment();
        p.unit = u;
        p.rfForwardW = dbl(n, "RfForwardPower");
        p.rfReflectedW = dbl(n, "RfReflectedPower");
        p.exposureTimeMs = intg(n, "ExposureTimeMs");
        p.gasFlowSccm = dbl(n, "GasFlow");
        p.chamberPressurePa = dbl(n, "ChamberPressure");
        p.electrodeHours = dbl(n, "ElectrodeHours");

        // ★ 배출 시각. 이 값이 젖음성 계산의 기준점이다.
        // PLC가 ns 단위 타임스탬프를 주면 그것을 쓰고, 없으면 스냅샷 시각으로 대체하되
        // 경고를 남긴다 — 대체값은 인덱스 주기만큼의 오차를 갖는다.
        Long exitNs = lng(n, "ExitTimestamp");
        if (exitNs != null && exitNs > 0) {
            p.exitAt = Instant.ofEpochMilli(exitNs / 1_000_000L);
        } else {
            p.exitAt = ts;
            log.warn("ST04.ExitTimestamp 없음 — 스냅샷 시각으로 대체 unit={} "
                    + "(젖음성 추정 정밀도 저하)", u.unitId);
        }

        p.computeDose();
        plasma.save(p);

        if (p.reflectionRatio() > 0.15) {
            log.warn("RF 반사파 비율 {}% — 정합 점검 필요 unit={}",
                    String.format("%.1f", p.reflectionRatio() * 100), u.unitId);
        }

        recordEvent(u, "ST04", ts, true, null, null);
        UnitStateMachine.transition(u, UnitState.PLASMA_TREATED);
    }

    // ───────────────────────── ST05 분주 (핵심 순서) ─────────────────────────

    private void handleSt05(CartridgeUnit u, JsonNode n, Instant ts) {
        if (dispense.findByUnitUnitId(u.unitId).isPresent()) return;   // 멱등

        if (u.solutionLot == null) u.solutionLot = genealogy.activeLot(MaterialType.SOLUTION);

        Integer ch = detectChannel(n);
        if (ch == null) {
            log.warn("분주 채널 식별 불가 unit={} — 계측 스킵", u.unitId);
            return;
        }

        DispenseMeasurement d = new DispenseMeasurement();
        d.unit = u;
        d.channel = ch;

        Long entryNs = lng(n, "EntryTimestamp");
        d.measuredAt = (entryNs != null && entryNs > 0)
                ? Instant.ofEpochMilli(entryNs / 1_000_000L) : ts;

        d.volumeMl = dbl(n, "Ch" + ch + ".Volume");
        d.visionLevelMl = dbl(n, "Ch" + ch + ".VisionLevel");
        d.pumpStrokeMm = dbl(n, "Ch" + ch + ".Stroke");
        d.correctionOffsetMl = dbl(n, "Ch" + ch + ".Offset");
        d.solutionTempC = dbl(n, "SolutionTemp");
        d.tankLevelPct = dbl(n, "TankLevel");
        d.nozzleDownMs = intg(n, "NozzleDownMs");

        // ★★ 반드시 save 이전. 순서가 바뀌면 젖음성 필드가 전부 NULL이 된다.
        PlasmaTreatment pt = plasma.findByUnitUnitId(u.unitId).orElse(null);
        Recipe recipe = recipes.findById(u.recipeId).orElse(null);
        wettability.annotate(d, pt, recipe);

        dispense.save(d);

        recordEvent(u, "ST05", ts, !d.outOfSpec(), d.outOfSpec() ? 10 : null, null);
        UnitStateMachine.transition(u, UnitState.DISPENSED);
    }

    /** 5채널 중 이 개체가 어느 채널에서 분주되었는지 판별. */
    private Integer detectChannel(JsonNode n) {
        for (int c = 1; c <= 5; c++) {
            JsonNode v = n.get("Ch" + c + ".Volume");
            if (v != null && !v.isNull() && v.asDouble() > 0) return c;
        }
        return null;
    }

    // ───────────────────────── ST06 / ST07 ─────────────────────────

    private void handleSt06(CartridgeUnit u, JsonNode n, Instant ts) {
        if (u.capLot == null) u.capLot = genealogy.activeLot(MaterialType.CAP);
        if (capping.findByUnitUnitId(u.unitId).isPresent()) return;

        CappingResult c = new CappingResult();
        c.unit = u;
        c.measuredAt = ts;
        c.torqueNm = dbl(n, "CapTorque");
        c.seatingConfirmed = bool(n, "SeatingConfirm");
        c.capPresent = bool(n, "CapPresent");
        capping.save(c);

        boolean ok = Boolean.TRUE.equals(c.seatingConfirmed)
                && Boolean.TRUE.equals(c.capPresent);
        recordEvent(u, "ST06", ts, ok, ok ? null : 20, null);

        if (ok) UnitStateMachine.transition(u, UnitState.CAPPED);
        else reject(u, "ST06", 20);
    }

    private void handleSt07(CartridgeUnit u, JsonNode n, Instant ts) {
        u.pocketIndex = intg(n, "PocketIndex");
        Integer packId = intg(n, "BlisterPackId");
        u.blisterPackId = packId != null ? packId.longValue()
                : genealogy.currentBlisterPackId();
        u.completedAt = ts;

        recordEvent(u, "ST07", ts, true, null, null);
        UnitStateMachine.transition(u, UnitState.PACKED);
        genealogy.consumeLots(u);
    }

    // ───────────────────────── 공통 ─────────────────────────

    private void recordEvent(CartridgeUnit u, String station, Instant ts,
                             boolean ok, Integer ngCode, Integer cycleMs) {
        if (events.existsByUnitUnitIdAndStation(u.unitId, station)) return;  // 멱등
        StationEvent e = new StationEvent();
        e.unit = u;
        e.station = station;
        e.occurredAt = ts;
        e.ok = ok;
        e.ngCode = ngCode;
        e.cycleTimeMs = cycleMs;
        events.save(e);
    }

    private void reject(CartridgeUnit u, String station, Integer ngCode) {
        u.ngStation = station;
        u.ngCode = ngCode;
        UnitStateMachine.transition(u, UnitState.REJECTED);
    }

    private static Double dbl(JsonNode n, String f) {
        JsonNode v = n.get(f);
        return (v == null || v.isNull()) ? null : v.asDouble();
    }

    private static Integer intg(JsonNode n, String f) {
        JsonNode v = n.get(f);
        return (v == null || v.isNull()) ? null : v.asInt();
    }

    private static Long lng(JsonNode n, String f) {
        JsonNode v = n.get(f);
        return (v == null || v.isNull()) ? null : v.asLong();
    }

    private static Boolean bool(JsonNode n, String f) {
        JsonNode v = n.get(f);
        return (v == null || v.isNull()) ? null : v.asDouble() > 0;
    }
}
