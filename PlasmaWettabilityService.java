package kr.bruin.vstar.mes.service;

import kr.bruin.vstar.mes.domain.Entities.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.Instant;
import java.util.List;

/**
 * 플라즈마 처리 후 젖음성 열화(hydrophobic recovery) 모델.
 *
 * ── 왜 이게 필요한가 ──────────────────────────────────────────
 * ST04에서 플라즈마 처리를 하면 고분자 용기 표면에 극성 작용기가 도입되어
 * 접촉각이 크게 떨어진다(친수성 증가). 그런데 이 상태는 준안정 상태다.
 * 표면의 저분자 사슬이 재배향하면서 극성기가 벌크 쪽으로 묻히기 때문에,
 * 시간이 지나면 접촉각이 원래 값 쪽으로 되돌아간다.
 *
 * 라인이 정상 가동 중이면 ST04→ST05는 약 12초(택트 6초 × 2스테이션)라
 * 회복이 거의 없다. 문제는 ST05 이후 구간에서 미세정지가 걸릴 때다.
 * 이미 플라즈마 처리를 마친 개체들이 버퍼에 서서 대기하게 되고,
 * 라인 재기동 시 이 개체들은 수 분간 회복이 진행된 표면 상태로 분주된다.
 *
 * 젖음성이 나쁘면:
 *   - 2.5 mL 액이 용기 벽면에 남거나 뭉쳐서 실충전량이 부족해진다
 *   - 메니스커스 형상이 달라져 액위 비전 판정이 흔들린다
 *   - 살균 효과의 균일성도 같이 의심 대상이 된다
 *
 * 즉 "분주는 정상이었는데 왜 이 구간만 불량이 몰렸나"의 답이 여기 있는 경우가 있고,
 * 계측하지 않으면 영원히 원인 미상으로 남는다.
 *
 * ── 모델 ────────────────────────────────────────────────────
 *   θ(t) = θ∞ − (θ∞ − θ0) · exp(−t/τ)
 *
 *   θ0 : 처리 직후 접촉각. 플라즈마 조건(순 흡수 에너지)의 함수
 *   θ∞ : 미처리 소재 고유 접촉각 (PP 계열이면 대략 95~100°)
 *   τ  : 회복 시상수. 소재·온습도 의존. 오프라인 실측 캘리브레이션 대상
 *
 * ── 캘리브레이션 절차 ────────────────────────────────────────
 *  1) 처리 조건을 3~5수준으로 바꿔가며 처리 직후 접촉각 측정 → θ0(dose) 회귀
 *  2) 한 조건에서 0, 1, 5, 15, 30, 60분 경과 후 접촉각 측정 → τ 피팅
 *  3) 라인에서는 접촉각을 못 재므로, 이후에는 dose와 경과시간만으로 추정
 *  4) 검증은 역방향으로 — 추정 θ가 높았던 개체군의 실제 분주 편차와
 *     비전 NG율이 유의하게 높은지 확인. 유의하면 그 데이터로 임계치를 정한다.
 *
 * 파라미터는 반드시 실측으로 대체해야 한다. 아래 기본값은 문헌 범위의
 * 출발점일 뿐이고, 발주사가 제공할 용기 소재와 용액 물성(계약 제4조)에
 * 따라 재피팅이 필수다.
 */
@Service
public class PlasmaWettabilityService {

    private static final Logger log = LoggerFactory.getLogger(PlasmaWettabilityService.class);

    /** 미처리 소재 고유 접촉각(deg). 소재 확정 후 실측으로 교체. */
    private double thetaInfinityDeg = 96.0;

    /** 회복 시상수(초). 실측 피팅 전 잠정값. */
    private double tauSeconds = 900.0;

    /** dose→θ0 회귀 계수: θ0 = a − b·ln(1 + dose/c) */
    private double a = 96.0;
    private double b = 42.0;
    private double c = 2.0;

    /** 분주 부적합 판정 임계 접촉각(deg). 실측 검증 후 확정. */
    private double suspectThresholdDeg = 55.0;

    /**
     * 파라미터는 설정으로 주입한다. 하드코딩하면 캘리브레이션 결과를 반영할 때마다
     * 재배포해야 하고, 무엇보다 "이 판정에 어떤 파라미터가 쓰였나"를
     * 감사에서 답할 수 없게 된다.
     */
    public PlasmaWettabilityService(kr.bruin.vstar.mes.config.WettabilityProperties props) {
        this.thetaInfinityDeg = props.thetaInfinityDeg();
        this.tauSeconds = props.tauSeconds();
        this.a = props.doseCoeffA();
        this.b = props.doseCoeffB();
        this.c = props.doseCoeffC();
        this.suspectThresholdDeg = props.suspectThresholdDeg();
        log.info("젖음성 모델 초기화: θ∞={}° τ={}s 임계={}° "
                + "(실측 캘리브레이션 전 잠정값 — NC-8 확인 필요)",
                thetaInfinityDeg, tauSeconds, suspectThresholdDeg);
    }

    // ───────────────────────────────────────────────────────

    /** 처리 직후 접촉각 추정. 순 흡수 에너지(J)가 클수록 낮아지되 포화한다. */
    public double theta0(double effectiveDoseJ) {
        double t0 = a - b * Math.log1p(Math.max(0, effectiveDoseJ) / c);
        return Math.max(5.0, Math.min(thetaInfinityDeg, t0));
    }

    /** 경과시간 t(초) 후의 접촉각 추정. */
    public double contactAngleAt(double effectiveDoseJ, double elapsedSeconds) {
        double t0 = theta0(effectiveDoseJ);
        double recovered = thetaInfinityDeg - (thetaInfinityDeg - t0)
                * Math.exp(-Math.max(0, elapsedSeconds) / tauSeconds);
        return Math.min(thetaInfinityDeg, recovered);
    }

    /**
     * 개체 하나의 분주 계측에 젖음성 추정치를 채운다.
     * ST05 계측 저장 직전에 호출한다.
     */
    public void annotate(DispenseMeasurement dm, PlasmaTreatment pt, Recipe recipe) {
        if (pt == null || pt.exitAt == null || dm.measuredAt == null) {
            log.warn("플라즈마 이력 누락 — 젖음성 추정 생략 unit={}",
                    dm.unit == null ? "?" : dm.unit.unitId);
            return;
        }

        long elapsedMs = Duration.between(pt.exitAt, dm.measuredAt).toMillis();
        dm.plasmaToDispenseMs = elapsedMs;

        if (pt.effectiveDoseJ == null) pt.computeDose();
        double dose = pt.effectiveDoseJ == null ? 0 : pt.effectiveDoseJ;

        double theta = contactAngleAt(dose, elapsedMs / 1000.0);
        dm.estimatedContactAngleDeg = theta;

        // 두 가지 독립 조건 중 하나라도 걸리면 의심 플래그.
        // (1) 물리 모델 추정 접촉각이 임계 초과
        // (2) 레시피에 정의된 허용 경과시간 초과 — 모델을 안 믿어도 걸리는 안전망
        boolean byModel = theta > suspectThresholdDeg;
        boolean byTime = recipe != null && recipe.maxPlasmaToDispenseMs != null
                && elapsedMs > recipe.maxPlasmaToDispenseMs;

        dm.wettabilitySuspect = byModel || byTime;

        if (dm.wettabilitySuspect) {
            log.info("젖음성 의심 unit={} ch={} elapsed={}s theta={}deg dose={}J (model={}, time={})",
                    dm.unit == null ? "?" : dm.unit.unitId, dm.channel,
                    elapsedMs / 1000, String.format("%.1f", theta),
                    String.format("%.2f", dose), byModel, byTime);
        }
    }

    /**
     * 라인 재기동 시 버퍼 대기 개체 처리 판정.
     *
     * 정지 복구 후 그냥 재기동하면, 이미 플라즈마를 마치고 대기 중이던 개체들이
     * 회복된 표면 상태로 분주 스테이션에 들어간다. 이걸 그대로 흘리면
     * 재기동 직후 구간에 불량이 몰리는데, 원인 분석에서는 "재기동 불안정"으로
     * 잘못 분류되기 쉽다.
     *
     * @return 배출해야 할 개체 목록
     */
    public List<CartridgeUnit> unitsToPurgeOnRestart(
            List<CartridgeUnit> bufferedUnits,
            List<PlasmaTreatment> treatments,
            Recipe recipe,
            Instant restartAt) {

        long limitMs = recipe != null && recipe.maxPlasmaToDispenseMs != null
                ? recipe.maxPlasmaToDispenseMs
                : defaultLimitMs(recipe);

        return bufferedUnits.stream().filter(u -> treatments.stream()
                .filter(p -> p.unit != null && p.unit.unitId.equals(u.unitId))
                .findFirst()
                .map(p -> Duration.between(p.exitAt, restartAt).toMillis() > limitMs)
                .orElse(false)
        ).toList();
    }

    /**
     * 레시피에 허용 경과시간이 없을 때의 기본값 산출.
     * 임계 접촉각에 도달하는 시각을 모델에서 역산한다.
     */
    public long defaultLimitMs(Recipe recipe) {
        double dose = 100.0;  // 보수적 기본 dose
        if (recipe != null && recipe.plasmaRfW != null && recipe.plasmaExposureMs != null) {
            dose = recipe.plasmaRfW * (recipe.plasmaExposureMs / 1000.0);
        }
        double t0 = theta0(dose);
        if (suspectThresholdDeg >= thetaInfinityDeg) return Long.MAX_VALUE;

        // θ(t) = threshold 를 t에 대해 푼다
        double ratio = (thetaInfinityDeg - suspectThresholdDeg) / (thetaInfinityDeg - t0);
        if (ratio <= 0 || ratio >= 1) return Long.MAX_VALUE;
        double tSec = -tauSeconds * Math.log(ratio);
        return (long) (tSec * 1000);
    }

    // ─────────────── 캘리브레이션 주입 ───────────────

    /**
     * 오프라인 접촉각 측정 결과로 파라미터를 갱신한다.
     * (elapsedSeconds, measuredThetaDeg) 쌍을 받아 τ를 최소제곱 피팅.
     */
    public void calibrateTau(List<double[]> samples, double doseJ) {
        double t0 = theta0(doseJ);
        double num = 0, den = 0;
        for (double[] s : samples) {
            double t = s[0], theta = s[1];
            if (t <= 0) continue;
            double y = (thetaInfinityDeg - theta) / (thetaInfinityDeg - t0);
            if (y <= 0 || y >= 1) continue;
            // ln(y) = -t/τ  →  τ = -t/ln(y)
            num += t * t;
            den += -t * Math.log(y);
        }
        if (den > 0) {
            this.tauSeconds = num / den;
            log.info("τ 캘리브레이션 완료: {}초", String.format("%.0f", tauSeconds));
        }
    }

    public void setThetaInfinityDeg(double v) { this.thetaInfinityDeg = v; }
    public void setSuspectThresholdDeg(double v) { this.suspectThresholdDeg = v; }
    public double getTauSeconds() { return tauSeconds; }
    public double getSuspectThresholdDeg() { return suspectThresholdDeg; }
}
