package kr.bruin.vstar.mes.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.openhtmltopdf.pdfboxout.PdfRendererBuilder;
import kr.bruin.vstar.mes.config.ApiExceptionHandler.NotFoundException;
import kr.bruin.vstar.mes.config.SatProperties;
import kr.bruin.vstar.mes.domain.Entities.*;
import kr.bruin.vstar.mes.repo.Repositories.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.io.ByteArrayOutputStream;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.*;

/**
 * SAT 판정 스냅샷 + 리포트 (FR-6.5, AC-9, 원칙 VIII).
 *
 * 계약 제6조: "SAT 최종 합격은 잔금 지급의 전제 조건이 된다."
 * 즉 이 클래스가 만드는 문서가 잔금 지급의 근거다. 따라서
 *
 *   1. 판정에 쓰인 설정값을 통째로 스냅샷에 기록한다.
 *      "그 숫자가 어떻게 나왔냐"에 답할 수 있어야 한다.
 *   2. 스냅샷은 수정·삭제 불가 (DB RULE).
 *   3. 동일 구간·동일 설정이면 항상 동일 결과 (AC-9).
 *
 * 98.7%가 가동률인지 양품률인지 OEE인지가 계약서에 없다 (NC-2).
 * 확정 전까지는 요청 파라미터로 받고, 무엇에 적용했는지를 리포트에 명시한다.
 */
@Service
public class SatReportService {

    private static final Logger log = LoggerFactory.getLogger(SatReportService.class);
    private static final DateTimeFormatter FMT =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm").withZone(ZoneId.of("Asia/Seoul"));

    private final SatAndSpcService spc;
    private final CartridgeUnitRepo units;
    private final DowntimeRepo downtimes;
    private final DispenseRepo dispense;
    private final SatProperties props;
    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper = new ObjectMapper();

    public SatReportService(SatAndSpcService spc, CartridgeUnitRepo units,
                            DowntimeRepo downtimes, DispenseRepo dispense,
                            SatProperties props, JdbcTemplate jdbc) {
        this.spc = spc; this.units = units; this.downtimes = downtimes;
        this.dispense = dispense; this.props = props; this.jdbc = jdbc;
    }

    // ══════════════════════ 판정 ══════════════════════

    @Transactional
    public Map<String, Object> evaluate(Map<String, Object> body) {
        Instant from = Instant.parse(str(body, "from"));
        Instant to = Instant.parse(str(body, "to"));

        // 설정 병합 — 요청이 우선, 없으면 서버 기본값
        int warmup = intOr(body, "warmupExcludeMinutes", props.warmupExcludeMinutes());
        double threshold = dblOr(body, "acceptanceThresholdPct", props.thresholdPct());
        String appliesTo = strOr(body, "thresholdAppliesTo",
                props.thresholdAppliesTo().name());
        @SuppressWarnings("unchecked")
        List<String> excludeCats = body.get("excludeCategories") instanceof List<?> l
                ? (List<String>) l : props.excludeCategories();
        String evaluatedBy = strOr(body, "evaluatedBy", "unknown");

        Instant effectiveFrom = from.plus(Duration.ofMinutes(warmup));
        if (!effectiveFrom.isBefore(to)) {
            throw new IllegalArgumentException(
                    "워밍업 제외 후 측정 구간이 남지 않습니다 (warmup=" + warmup + "분)");
        }

        List<DowntimeEvent> dts = downtimes.findByStartedAtBetween(effectiveFrom, to);
        // 요청 설정에 따라 제외 플래그를 계산해 서비스에 넘긴다.
        // 원본 데이터는 건드리지 않는다 (append-only).
        dts.forEach(d -> {
            if (d.category != null && excludeCats.contains(d.category.name())) {
                d.excludedFromSat = true;
            }
        });

        var r = spc.evaluate(effectiveFrom, to,
                units.findByStartedAtBetween(effectiveFrom, to), dts, threshold);

        double judged = switch (appliesTo) {
            case "QUALITY" -> r.qualityPct();
            case "OEE" -> r.oeePct();
            default -> r.availabilityPct();
        };
        boolean passed = judged >= threshold && r.meetsThroughput();

        Long id = persist(from, to, effectiveFrom, r, threshold, appliesTo,
                warmup, excludeCats, evaluatedBy, passed);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("evaluationId", id);
        out.put("evaluatedAt", Instant.now());
        out.put("period", Map.of("requestedFrom", from, "effectiveFrom", effectiveFrom, "to", to));
        out.put("settings", Map.of(
                "thresholdPct", threshold,
                "thresholdAppliesTo", appliesTo,
                "warmupExcludeMinutes", warmup,
                "excludeCategories", excludeCats));
        out.put("availabilityPct", round(r.availabilityPct(), 2));
        out.put("performancePct", round(r.performancePct(), 2));
        out.put("qualityPct", round(r.qualityPct(), 2));
        out.put("oeePct", round(r.oeePct(), 2));
        out.put("actualEaPerHr", round(r.actualEaPerHr(), 1));
        out.put("meanTactMs", round(r.meanTactMs(), 0));
        out.put("totalUnits", r.totalUnits());
        out.put("goodUnits", r.goodUnits());
        out.put("grossMs", r.grossDurationMs());
        out.put("excludedMs", r.excludedMs());
        out.put("downtimeMs", r.downtimeMs());
        out.put("downtimeByCategory", r.downtimeByCategory());
        out.put("judgedValue", round(judged, 2));
        out.put("meetsThroughput", r.meetsThroughput());
        out.put("passed", passed);
        out.put("notes", r.notes());

        log.info("SAT 판정 #{} — {} {}% (기준 {}%) / {} ea/hr → {}",
                id, appliesTo, round(judged, 2), threshold,
                round(r.actualEaPerHr(), 1), passed ? "합격" : "불합격");
        return out;
    }

    private Long persist(Instant from, Instant to, Instant effFrom,
                         SatAndSpcService.SatResult r, double threshold, String appliesTo,
                         int warmup, List<String> excludeCats, String by, boolean passed) {
        try {
            Map<String, Object> notes = Map.of(
                    "notes", r.notes(),
                    "settings", Map.of(
                            "thresholdAppliesTo", appliesTo,
                            "warmupExcludeMinutes", warmup,
                            "excludeCategories", excludeCats,
                            "effectiveFrom", effFrom.toString(),
                            "contractTactMs", props.contractTactMs(),
                            "contractTargetEaPerHr", props.contractTargetEaPerHr()),
                    "downtimeByCategory", r.downtimeByCategory());

            return jdbc.queryForObject("""
                    INSERT INTO sat_evaluation
                      (period_from, period_to, gross_ms, excluded_ms, downtime_ms,
                       availability_pct, quality_pct, performance_pct, oee_pct,
                       total_units, good_units, actual_ea_per_hr, mean_tact_ms,
                       threshold_pct, passed, notes, evaluated_by)
                    VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?::jsonb,?)
                    RETURNING id
                    """, Long.class,
                    java.sql.Timestamp.from(from), java.sql.Timestamp.from(to),
                    r.grossDurationMs(), r.excludedMs(), r.downtimeMs(),
                    r.availabilityPct(), r.qualityPct(), r.performancePct(), r.oeePct(),
                    r.totalUnits(), r.goodUnits(), r.actualEaPerHr(), r.meanTactMs(),
                    threshold, passed, mapper.writeValueAsString(notes), by);
        } catch (Exception e) {
            throw new IllegalStateException("SAT 판정 저장 실패", e);
        }
    }

    // ══════════════════════ 조회 / 리포트 ══════════════════════

    public Map<String, Object> get(Long id) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT * FROM sat_evaluation WHERE id = ?", id);
        if (rows.isEmpty()) throw new NotFoundException("SAT 판정 없음: " + id);
        return rows.get(0);
    }

    public byte[] renderPdf(Long id) {
        Map<String, Object> e = get(id);
        String html = buildHtml(e);
        try (ByteArrayOutputStream os = new ByteArrayOutputStream()) {
            PdfRendererBuilder b = new PdfRendererBuilder();
            b.useFastMode();
            b.withHtmlContent(html, null);
            b.toStream(os);
            b.run();
            return os.toByteArray();
        } catch (Exception ex) {
            throw new IllegalStateException("PDF 생성 실패", ex);
        }
    }

    /**
     * 리포트 본문.
     * 분모/분자와 제외 사유를 반드시 노출한다. 결과 숫자만 적힌 리포트는
     * SAT 현장에서 근거로 쓸 수 없다.
     */
    private String buildHtml(Map<String, Object> e) {
        boolean passed = Boolean.TRUE.equals(e.get("passed"));
        return """
            <html><head><meta charset="utf-8"><style>
              body{font-family:sans-serif;font-size:11pt;margin:30px}
              h1{font-size:16pt;border-bottom:2px solid #333;padding-bottom:6px}
              h2{font-size:12pt;margin-top:22px}
              table{width:100%%;border-collapse:collapse;margin:10px 0}
              th,td{border:1px solid #bbb;padding:6px 8px;text-align:left}
              th{background:#eee;width:34%%}
              .verdict{font-size:14pt;font-weight:bold;padding:10px;
                       background:%s;color:#fff;text-align:center;margin:14px 0}
              .note{font-size:9.5pt;color:#555;line-height:1.6}
            </style></head><body>
            <h1>V-STAR 카트리지 조립 자동화 장비 — 현장 검수(SAT) 판정서</h1>
            <p class="note">발주사 ㈜라피부 · 제작사 Bruin · 계약 제6조에 따른 검수 결과</p>

            <div class="verdict">%s</div>

            <h2>1. 측정 구간</h2>
            <table>
              <tr><th>요청 구간</th><td>%s ~ %s</td></tr>
              <tr><th>총 시간</th><td>%.1f 분</td></tr>
              <tr><th>제외 시간 (발주사 귀책·계획정지)</th><td>%.1f 분</td></tr>
              <tr><th>제작사 귀책 정지</th><td>%.1f 분</td></tr>
            </table>

            <h2>2. 판정 결과</h2>
            <table>
              <tr><th>가동률 (Availability)</th><td>%.2f %%</td></tr>
              <tr><th>성능 (Performance)</th><td>%.2f %%</td></tr>
              <tr><th>양품률 (Quality)</th><td>%.2f %%</td></tr>
              <tr><th>종합 설비효율 (OEE)</th><td>%.2f %%</td></tr>
              <tr><th>합격 기준</th><td>%.1f %%</td></tr>
            </table>

            <h2>3. 생산량</h2>
            <table>
              <tr><th>실측 생산량</th><td>%.1f ea/hr</td></tr>
              <tr><th>계약 목표</th><td>600 ea/hr 이상 (계약 제1조)</td></tr>
              <tr><th>실측 평균 택트</th><td>%.0f ms</td></tr>
              <tr><th>계약 명시 택트</th><td>6,000 ms (계약 제2조)</td></tr>
              <tr><th>총 투입 / 양품</th><td>%s ea / %s ea</td></tr>
            </table>

            <h2>4. 판정 근거 및 특기사항</h2>
            <div class="note">%s</div>

            <h2>5. 서명</h2>
            <table>
              <tr><th>발주사 ㈜라피부</th><td style="height:50px"></td></tr>
              <tr><th>제작사 Bruin</th><td style="height:50px"></td></tr>
              <tr><th>판정 실행자 / 일시</th><td>%s / %s</td></tr>
            </table>
            </body></html>
            """.formatted(
                passed ? "#2e7d4f" : "#b3352c",
                passed ? "합 격 (PASS)" : "불합격 (FAIL)",
                FMT.format(toInstant(e.get("period_from"))),
                FMT.format(toInstant(e.get("period_to"))),
                num(e, "gross_ms") / 60000.0,
                num(e, "excluded_ms") / 60000.0,
                num(e, "downtime_ms") / 60000.0,
                num(e, "availability_pct"), num(e, "performance_pct"),
                num(e, "quality_pct"), num(e, "oee_pct"), num(e, "threshold_pct"),
                num(e, "actual_ea_per_hr"), num(e, "mean_tact_ms"),
                e.get("total_units"), e.get("good_units"),
                String.valueOf(e.get("notes")).replace("\",\"", "<br>"),
                e.get("evaluated_by"), FMT.format(toInstant(e.get("evaluated_at"))));
    }

    private static Instant toInstant(Object o) {
        if (o instanceof java.sql.Timestamp t) return t.toInstant();
        if (o instanceof Instant i) return i;
        return Instant.now();
    }
    private static double num(Map<String, Object> m, String k) {
        Object v = m.get(k); return v instanceof Number n ? n.doubleValue() : 0;
    }
    private static double round(double v, int d) {
        double f = Math.pow(10, d); return Math.round(v * f) / f;
    }
    private static String str(Map<String, Object> m, String k) {
        Object v = m.get(k);
        if (v == null) throw new IllegalArgumentException(k + "는 필수입니다");
        return v.toString();
    }
    private static String strOr(Map<String, Object> m, String k, String d) {
        Object v = m.get(k); return v == null ? d : v.toString();
    }
    private static int intOr(Map<String, Object> m, String k, int d) {
        Object v = m.get(k); return v instanceof Number n ? n.intValue() : d;
    }
    private static double dblOr(Map<String, Object> m, String k, double d) {
        Object v = m.get(k); return v instanceof Number n ? n.doubleValue() : d;
    }
}
