package kr.bruin.vstar.edge;

import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * V-STAR 설비 OPC UA 태그 카탈로그.
 *
 * 이 파일이 곧 제어반 업체와의 인터페이스 계약서다.
 * 계약 제5조 1단계(상세설계 및 승인, 3주) 안에 이 목록을 확정해야 한다.
 * 승인도 확정 이후에는 태그 추가가 제어반 재작업 사유가 되므로,
 * "나중에 필요할지도 모르는" 태그는 지금 넣어두는 편이 압도적으로 싸다.
 */
public final class TagCatalog {

    /** 수집 방식. 태그 성격에 따라 부하가 100배 차이난다. */
    public enum Mode {
        /** 주기 폴링 — 느리게 변하는 상태값 */
        POLL,
        /** 변화 구독 — 접점, 알람 */
        SUBSCRIBE,
        /** 개체 트리거 동기 — 인덱스 완료 시점에 개체 단위로 스냅샷 */
        UNIT_TRIGGERED,
        /** 파형 버퍼 — PLC 링버퍼를 통째로 읽음 */
        WAVEFORM
    }

    public record Tag(
            String key,
            String nodeId,
            String station,
            Mode mode,
            int intervalMs,
            String unit,
            String description,
            boolean critical
    ) {}

    private TagCatalog() {}

    public static final List<Tag> TAGS = List.of(

            // ───────────────────────── ST01 바디 공급 ─────────────────────────
            new Tag("ST01.FeedRate", "ns=3;s=ST01.FeedRate", "ST01",
                    Mode.POLL, 1000, "ea/min", "리니어피더 실공급률", false),
            new Tag("ST01.BowlAmplitude", "ns=3;s=ST01.BowlAmp", "ST01",
                    Mode.POLL, 1000, "%", "볼피더① 진동 진폭 지령", false),
            new Tag("ST01.TrackFull", "ns=3;s=ST01.TrackFullSw", "ST01",
                    Mode.SUBSCRIBE, 0, "bool", "트랙 만재 감지", false),
            new Tag("ST01.LowLevelAlarm", "ns=3;s=ST01.LowLvlAlm", "ST01",
                    Mode.SUBSCRIBE, 0, "bool", "공급 잔량 부족 (계약 제3조 명시)", true),
            new Tag("ST01.StarvedTimeMs", "ns=3;s=ST01.StarvedAcc", "ST01",
                    Mode.POLL, 1000, "ms", "결품 누적시간", true),

            // ──────────────────── ST02 용기 조립 & 검사 ────────────────────
            new Tag("ST02.PressForce", "ns=3;s=ST02.PressForce", "ST02",
                    Mode.UNIT_TRIGGERED, 0, "N", "압입 최대하중", true),
            new Tag("ST02.PressDepth", "ns=3;s=ST02.PressDepth", "ST02",
                    Mode.UNIT_TRIGGERED, 0, "mm", "압입 최종 깊이", true),
            new Tag("ST02.PressCurve", "ns=3;s=ST02.CurveBuffer", "ST02",
                    Mode.WAVEFORM, 0, "N[]", "압입 force-displacement 파형 (128pt)", true),
            new Tag("ST02.AssyOk", "ns=3;s=ST02.AssyOkSensor", "ST02",
                    Mode.UNIT_TRIGGERED, 0, "bool", "조립 상태 확인 센서", true),
            new Tag("ST02.NgCode", "ns=3;s=ST02.NgCode", "ST02",
                    Mode.UNIT_TRIGGERED, 0, "enum", "0=OK 1=미조립 2=이중조립 3=이물", true),
            new Tag("ST02.NgEjectCount", "ns=3;s=ST02.NgEjectCnt", "ST02",
                    Mode.POLL, 5000, "ea", "NG 선별 배출 누계", true),

            // ─────────────────────── ST03 90° 회전 이재 ───────────────────────
            new Tag("ST03.CycleTimeMs", "ns=3;s=ST03.CycleTime", "ST03",
                    Mode.UNIT_TRIGGERED, 0, "ms", "이재 사이클타임", false),
            new Tag("ST03.VacuumPressure", "ns=3;s=ST03.VacPress", "ST03",
                    Mode.POLL, 1000, "kPa", "픽커 진공압 (패드 마모 지표)", false),
            new Tag("ST03.DropDetect", "ns=3;s=ST03.DropSw", "ST03",
                    Mode.SUBSCRIBE, 0, "bool", "낙하 감지", true),

            // ────────────────── ST04 플라즈마 살균 (품질 핵심) ──────────────────
            new Tag("ST04.RfForwardPower", "ns=3;s=ST04.RfFwd", "ST04",
                    Mode.UNIT_TRIGGERED, 0, "W", "RF 진행파 전력", true),
            new Tag("ST04.RfReflectedPower", "ns=3;s=ST04.RfRef", "ST04",
                    Mode.UNIT_TRIGGERED, 0, "W", "RF 반사파 — 정합 불량 = 처리 미달", true),
            new Tag("ST04.ExposureTimeMs", "ns=3;s=ST04.ExpTime", "ST04",
                    Mode.UNIT_TRIGGERED, 0, "ms", "플라즈마 노출시간", true),
            new Tag("ST04.GasFlow", "ns=3;s=ST04.MfcFlow", "ST04",
                    Mode.POLL, 1000, "sccm", "공정가스 유량", true),
            new Tag("ST04.ChamberPressure", "ns=3;s=ST04.ChPress", "ST04",
                    Mode.POLL, 1000, "Pa", "챔버 압력", true),
            new Tag("ST04.ElectrodeHours", "ns=3;s=ST04.ElecHrs", "ST04",
                    Mode.POLL, 60000, "hr", "전극 누적 사용시간 (소모품)", false),
            new Tag("ST04.ExitTimestamp", "ns=3;s=ST04.ExitTs", "ST04",
                    Mode.UNIT_TRIGGERED, 0, "ns", "★ ST04 배출 시각 — 젖음성 열화 계산 기준점", true),

            // ────────────────── ST05 5채널 분주 (정밀도 핵심) ──────────────────
            // 5채널 × 4항목. 채널을 뭉치면 채널간 편차가 공통원인에 묻힌다.
            new Tag("ST05.Ch1.Volume", "ns=3;s=ST05.Ch1.Vol", "ST05",
                    Mode.UNIT_TRIGGERED, 0, "mL", "1채널 분주량 (목표 2.500, 관리 ±0.050)", true),
            new Tag("ST05.Ch2.Volume", "ns=3;s=ST05.Ch2.Vol", "ST05",
                    Mode.UNIT_TRIGGERED, 0, "mL", "2채널 분주량", true),
            new Tag("ST05.Ch3.Volume", "ns=3;s=ST05.Ch3.Vol", "ST05",
                    Mode.UNIT_TRIGGERED, 0, "mL", "3채널 분주량", true),
            new Tag("ST05.Ch4.Volume", "ns=3;s=ST05.Ch4.Vol", "ST05",
                    Mode.UNIT_TRIGGERED, 0, "mL", "4채널 분주량", true),
            new Tag("ST05.Ch5.Volume", "ns=3;s=ST05.Ch5.Vol", "ST05",
                    Mode.UNIT_TRIGGERED, 0, "mL", "5채널 분주량", true),
            new Tag("ST05.Ch1.Stroke", "ns=3;s=ST05.Ch1.Stroke", "ST05",
                    Mode.UNIT_TRIGGERED, 0, "mm", "1채널 펌프 스트로크 지령", true),
            new Tag("ST05.Ch1.VisionLevel", "ns=3;s=ST05.Ch1.VisLvl", "ST05",
                    Mode.UNIT_TRIGGERED, 0, "mL", "1채널 액위 비전 환산값 (계약 제3조 PC Vision)", true),
            new Tag("ST05.Ch1.Offset", "ns=3;s=ST05.Ch1.Offset", "ST05",
                    Mode.POLL, 10000, "mL", "1채널 개별 보정값", true),
            new Tag("ST05.SolutionTemp", "ns=3;s=ST05.SolTemp", "ST05",
                    Mode.POLL, 5000, "degC", "용액 온도 — 점도 지배 인자", true),
            new Tag("ST05.TankLevel", "ns=3;s=ST05.TankLvl", "ST05",
                    Mode.POLL, 10000, "%", "용액 탱크 잔량 (헤드압 변동 요인)", true),
            new Tag("ST05.NozzleDownMs", "ns=3;s=ST05.NzlDown", "ST05",
                    Mode.UNIT_TRIGGERED, 0, "ms", "노즐 하강 체류시간", false),
            new Tag("ST05.EntryTimestamp", "ns=3;s=ST05.EntryTs", "ST05",
                    Mode.UNIT_TRIGGERED, 0, "ns", "★ ST05 진입 시각 — 젖음성 열화 계산 종점", true),

            // ───────────────────────── ST06 캡핑 ─────────────────────────
            new Tag("ST06.CapTorque", "ns=3;s=ST06.CapTorque", "ST06",
                    Mode.UNIT_TRIGGERED, 0, "N.m", "캡 체결 토크", true),
            new Tag("ST06.SeatingConfirm", "ns=3;s=ST06.SeatOk", "ST06",
                    Mode.UNIT_TRIGGERED, 0, "bool", "체결 확인 센서 (계약 제3조 명시)", true),
            new Tag("ST06.CapPresent", "ns=3;s=ST06.CapPresent", "ST06",
                    Mode.UNIT_TRIGGERED, 0, "bool", "캡 공급 유무", true),
            new Tag("ST06.Feeder3Jam", "ns=3;s=ST06.F3JamAlm", "ST06",
                    Mode.SUBSCRIBE, 0, "bool", "볼피더③ 재밍 — 다운타임 1위 후보", true),
            new Tag("ST06.Feeder3FeedRate", "ns=3;s=ST06.F3Rate", "ST06",
                    Mode.POLL, 1000, "ea/min", "볼피더③ 공급률 (재밍 선행지표)", true),
            new Tag("ST06.Feeder3StarvedMs", "ns=3;s=ST06.F3Starved", "ST06",
                    Mode.POLL, 1000, "ms", "볼피더③ 결품 누적", true),

            // ─────────────────── ST07 블리스터 배출 ───────────────────
            new Tag("ST07.BlisterCount", "ns=3;s=ST07.BlisterCnt", "ST07",
                    Mode.POLL, 5000, "ea", "블리스터 배출 누계", false),
            new Tag("ST07.LaneStatus", "ns=3;s=ST07.LaneSts", "ST07",
                    Mode.POLL, 2000, "bitmask", "10채널 레인 상태", false),
            new Tag("ST07.PocketIndex", "ns=3;s=ST07.PocketIdx", "ST07",
                    Mode.UNIT_TRIGGERED, 0, "int", "적재 포켓 번호 — 회수 대응 최종 단위", true),

            // ───────────────────── 라인 공통 ─────────────────────
            new Tag("LINE.State", "ns=3;s=LINE.State", "LINE",
                    Mode.SUBSCRIBE, 0, "enum", "0=STOP 1=RUN 2=IDLE 3=ALARM 4=SETUP", true),
            new Tag("LINE.TactMs", "ns=3;s=LINE.TactActual", "LINE",
                    Mode.POLL, 1000, "ms", "실측 택트 (계약 기준 6000ms)", true),
            new Tag("LINE.GoodCount", "ns=3;s=LINE.GoodCnt", "LINE",
                    Mode.POLL, 5000, "ea", "양품 누계 — SAT 양품률 산출 기준", true),
            new Tag("LINE.TotalCount", "ns=3;s=LINE.TotalCnt", "LINE",
                    Mode.POLL, 5000, "ea", "총 투입 누계", true),
            new Tag("LINE.StopReasonCode", "ns=3;s=LINE.StopCode", "LINE",
                    Mode.SUBSCRIBE, 0, "int", "정지 사유 코드 — OEE 손실 분해의 핵심", true),
            new Tag("LINE.RecipeId", "ns=3;s=LINE.RecipeId", "LINE",
                    Mode.POLL, 10000, "string", "현재 적용 레시피 ID", true),
            new Tag("LINE.DoorInterlock", "ns=3;s=LINE.DoorItlk", "LINE",
                    Mode.SUBSCRIBE, 0, "bool", "도어 인터록 (읽기 전용, 제어는 하드와이어드)", true)
    );

    public static Map<Mode, List<Tag>> byMode() {
        return TAGS.stream().collect(Collectors.groupingBy(Tag::mode));
    }

    public static List<Tag> ofStation(String station) {
        return TAGS.stream().filter(t -> t.station().equals(station)).toList();
    }

    /** 계약 협의용 태그 목록 출력. 제어반 업체 전달 문서로 그대로 쓴다. */
    public static String toInterfaceSpec() {
        StringBuilder sb = new StringBuilder();
        sb.append("| 태그키 | NodeId | 공정 | 수집방식 | 주기(ms) | 단위 | 설명 | 필수 |\n");
        sb.append("|---|---|---|---|---|---|---|---|\n");
        for (Tag t : TAGS) {
            sb.append(String.format("| %s | %s | %s | %s | %d | %s | %s | %s |%n",
                    t.key(), t.nodeId(), t.station(), t.mode(),
                    t.intervalMs(), t.unit(), t.description(), t.critical() ? "★" : ""));
        }
        return sb.toString();
    }
}
