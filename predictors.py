"""
예측 모델 4종.

설계 원칙: 각 모델은 "확률 + 근거 피처 + 권고 조치"를 함께 반환한다.
확률만 던지면 현장에서 아무도 안 쓴다. 왜 그렇게 판단했는지가 같이 나와야
작업자가 검증하고 신뢰가 쌓인다.

모델 선택 기준은 데이터 양이다. 라인 초기에는 실적 데이터가 없으므로
P1/P3은 물리·통계 기반으로 먼저 돌리고, 데이터가 쌓이면 학습 모델로 교체한다.
P2는 생존분석이라 상대적으로 적은 데이터로도 동작한다.
"""

from __future__ import annotations

from dataclasses import dataclass
from typing import Literal

import numpy as np
import pandas as pd

from .features import FEATURE_NAMES, TARGET_VOLUME_ML, TOLERANCE_ML

Severity = Literal["info", "warn", "critical"]


@dataclass
class Prediction:
    model_id: str
    target: str
    probability: float | None
    value: float | None
    unit: str
    horizon_min: int
    severity: Severity
    drivers: list[tuple[str, float]]     # (피처명, 기여도)
    recommendation: str

    def to_dict(self) -> dict:
        return {
            "model_id": self.model_id,
            "target": self.target,
            "probability": self.probability,
            "value": self.value,
            "unit": self.unit,
            "horizon_min": self.horizon_min,
            "severity": self.severity,
            "drivers": [{"feature": k, "contribution": round(v, 4)} for k, v in self.drivers],
            "recommendation": self.recommendation,
        }


# ══════════════════ P1: 분주량 드리프트 (채널별) ══════════════════

class DispenseDriftPredictor:
    """
    30분 내 채널별 분주량이 ±2%(±0.050 mL)를 벗어날 확률.

    통계 기반 1단계(즉시 가동 가능):
      EWMA로 추세를 뽑고, 현재 잔여 여유폭을 추세 속도로 나눠 도달 시간을 낸다.
      잔차 표준편차로 불확실성을 씌워 확률화한다.

    학습 기반 2단계(데이터 축적 후):
      LightGBM 이진분류. 라벨은 t+30분 윈도우의 실제 OOS 발생 여부.
      피처는 현재 윈도우 벡터 + 최근 10윈도우 시계열 통계.

    온도가 핵심 교란 인자다. 점도는 온도에 지수적으로 의존하므로
    용액 온도가 오르면 같은 스트로크로도 토출량이 변한다. 라인 초반과 후반의
    벌크 온도 차가 그대로 드리프트로 나타난다.
    """

    HORIZON_MIN = 30
    EWMA_ALPHA = 0.2

    def __init__(self, model=None):
        self.model = model  # LightGBM Booster or None

    def predict(self, history: pd.DataFrame, channel: int) -> Prediction:
        g = history[history["channel"] == channel].sort_values("measured_at")
        vols = g["volume_ml"].dropna().to_numpy()

        if len(vols) < 20:
            return Prediction(
                "P1", f"ST05.Ch{channel}.drift", None, None, "mL",
                self.HORIZON_MIN, "info", [],
                "표본 부족 — 판정 보류 (20개체 이상 필요)")

        ewma = pd.Series(vols).ewm(alpha=self.EWMA_ALPHA).mean().to_numpy()
        resid_sd = float(np.std(vols - ewma)) or 1e-6

        # 분당 드리프트 속도
        t = (g["measured_at"] - g["measured_at"].min()).dt.total_seconds().to_numpy() / 60.0
        t = t[-len(ewma):]
        slope = float(np.polyfit(t, ewma, 1)[0]) if t.std() > 0 else 0.0

        current = float(ewma[-1])
        projected = current + slope * self.HORIZON_MIN

        # 30분 후 예측치가 관리한계를 넘을 확률 (정규 근사)
        usl, lsl = TARGET_VOLUME_ML + TOLERANCE_ML, TARGET_VOLUME_ML - TOLERANCE_ML
        sd_proj = resid_sd * np.sqrt(1 + self.HORIZON_MIN / 10)  # 예측 지평이 멀수록 불확실
        p_high = _norm_sf((usl - projected) / sd_proj)
        p_low = _norm_sf((projected - lsl) / sd_proj)
        prob = float(min(1.0, p_high + p_low))

        # 기여 요인
        drivers: list[tuple[str, float]] = [
            ("drift_slope_ml_per_min", slope),
            ("current_ewma_ml", current - TARGET_VOLUME_ML),
            ("residual_sd_ml", resid_sd),
        ]
        temp = g.get("solution_temp_c")
        if temp is not None and temp.notna().sum() > 3:
            tt = t[-temp.notna().sum():]
            tslope = float(np.polyfit(tt, temp.dropna().to_numpy(), 1)[0]) if tt.std() > 0 else 0.0
            drivers.append(("solution_temp_slope_c_per_min", tslope))

        gap = g.get("pump_vision_gap_ml")
        if gap is not None and gap.notna().any():
            drivers.append(("pump_vision_gap_ml", float(gap.dropna().mean())))

        severity: Severity = "critical" if prob > 0.6 else "warn" if prob > 0.25 else "info"
        rec = self._recommend(slope, current, drivers, prob)

        return Prediction("P1", f"ST05.Ch{channel}.drift", prob, projected, "mL",
                          self.HORIZON_MIN, severity, drivers, rec)

    @staticmethod
    def _recommend(slope, current, drivers, prob) -> str:
        if prob <= 0.25:
            return "정상 범위 — 조치 불필요"
        d = dict(drivers)
        parts = []
        if abs(d.get("solution_temp_slope_c_per_min", 0)) > 0.02:
            parts.append("용액 온도 추세가 뚜렷함 — 항온 자켓·탱크 교반 상태 확인")
        if abs(d.get("pump_vision_gap_ml", 0)) > 0.02:
            parts.append("펌프 토출량과 비전 액위 괴리 — 노즐 잔류·벽면 부착 의심, "
                         "플라즈마 젖음성(P3) 결과 함께 확인")
        if abs(slope) > 0.001:
            direction = "증가" if slope > 0 else "감소"
            parts.append(f"분당 {abs(slope)*1000:.2f} µL {direction} 추세 — "
                         f"해당 채널 보정 오프셋 {-slope*30*1000:.1f} µL 선반영 검토")
        if not parts:
            parts.append("산포 확대 — 펌프 시일·체크밸브 점검")
        return " / ".join(parts)


# ══════════════════ P2: 볼피더 ③ 캡 재밍 ══════════════════

class CapFeederJamPredictor:
    """
    다음 재밍까지의 잔여 시간.

    고무 캡은 마찰계수가 높고 서로 엉키기 쉬워서 정렬 볼피더 재밍률이
    금속·경질 플라스틱 대비 확연히 높다. 이 라인의 다운타임 1위 후보다.

    선행 지표는 "재밍 알람"이 아니라 공급률 하강이다. 완전히 막히기 전에
    트랙에서 캡이 겹치거나 자세 불량으로 리젝되는 비율이 먼저 올라가고,
    그 결과로 실공급률이 떨어지면서 하류 결품 시간이 누적된다.

    Weibull AFT(가속실패시간) 모델을 쓴다. 공변량은
      - 최근 공급률 기울기 (하강할수록 임박)
      - 결품 누적시간 비율
      - 캡 로트 (로트가 바뀌면 형상 산포가 바뀐다)
      - 볼 진폭 대비 실공급률 효율
    """

    def __init__(self, aft_model=None, baseline_mtbf_min: float = 95.0):
        self.model = aft_model          # lifelines.WeibullAFTFitter
        self.baseline_mtbf_min = baseline_mtbf_min

    def predict(self, window: dict, minutes_since_last_jam: float) -> Prediction:
        rate_slope = window.get("f3_rate_slope", 0.0)
        starved = window.get("f3_starved_ratio", 0.0)
        rate = window.get("f3_rate", 0.0)

        if self.model is not None:
            df = pd.DataFrame([{
                "rate_slope": rate_slope,
                "starved_ratio": starved,
                "feed_rate": rate,
                "elapsed": minutes_since_last_jam,
            }])
            median_ttf = float(self.model.predict_median(df).iloc[0])
            remaining = max(0.0, median_ttf - minutes_since_last_jam)
        else:
            # 모델 학습 전 폴백: 열화 인자로 MTBF를 축소
            degrade = 1.0
            if rate_slope < -0.5:
                degrade *= max(0.25, 1 + rate_slope / 4)   # 공급률 하강
            if starved > 2.0:
                degrade *= max(0.3, 1 - starved / 20)       # 결품 누적
            remaining = max(0.0, self.baseline_mtbf_min * degrade - minutes_since_last_jam)

        # 잔여시간 → 30분 내 발생확률 (지수 근사)
        prob = float(1 - np.exp(-30.0 / max(1.0, remaining))) if remaining > 0 else 1.0

        drivers = [
            ("f3_rate_slope", rate_slope),
            ("f3_starved_ratio", starved),
            ("f3_rate", rate),
            ("minutes_since_last_jam", minutes_since_last_jam),
        ]
        severity: Severity = "critical" if remaining < 10 else "warn" if remaining < 30 else "info"

        if severity == "info":
            rec = "정상 — 조치 불필요"
        else:
            rec = (f"잔여 정상가동 예상 {remaining:.0f}분. "
                   "다음 계획 정지 시점을 앞당겨 볼피더③ 트랙·게이트 청소 권장. "
                   "캡 로트가 최근 변경되었다면 형상 산포 확인 필요")
            if rate_slope < -1.0:
                rec += " / 공급률 급락 중 — 즉시 트랙 육안 점검"

        return Prediction("P2", "ST06.Feeder3.jam", prob, remaining, "min",
                          30, severity, drivers, rec)


# ══════════════════ P3: 플라즈마 젖음성 열화 ══════════════════

class WettabilityPredictor:
    """
    ST04 처리 후 경과시간에 따른 접촉각 회복 추정.

    Java MES(PlasmaWettabilityService)가 개체 단위로 이미 계산해 두지만,
    여기서는 (a) 윈도우 단위 집계 판정과 (b) 파라미터 재캘리브레이션을 맡는다.

    검증 방식이 핵심이다. 접촉각을 라인에서 직접 못 재므로,
    추정 θ가 높은 개체군의 실제 pump-vision gap이 유의하게 큰지를 확인한다.
    유의하면 모델이 실제 물리를 잡고 있는 것이고, 그 상관계수가
    임계값 결정의 근거가 된다.
    """

    def __init__(self, theta_inf=96.0, tau_s=900.0, a=96.0, b=42.0, c=2.0,
                 threshold_deg=55.0):
        self.theta_inf, self.tau_s = theta_inf, tau_s
        self.a, self.b, self.c = a, b, c
        self.threshold_deg = threshold_deg

    def theta0(self, dose_j: float) -> float:
        return float(np.clip(self.a - self.b * np.log1p(max(0.0, dose_j) / self.c),
                             5.0, self.theta_inf))

    def theta(self, dose_j: float, elapsed_s: float) -> float:
        t0 = self.theta0(dose_j)
        return float(min(self.theta_inf,
                         self.theta_inf - (self.theta_inf - t0)
                         * np.exp(-max(0.0, elapsed_s) / self.tau_s)))

    def predict(self, window: dict) -> Prediction:
        p95_elapsed = window.get("plasma_elapsed_p95_s", 0.0)
        theta_p95 = window.get("wet_theta_p95", 0.0)
        suspect_rate = window.get("wet_suspect_rate", 0.0)
        gap = window.get("disp_pump_vision_gap", 0.0)

        severity: Severity = ("critical" if suspect_rate > 5 else
                              "warn" if suspect_rate > 1 or theta_p95 > self.threshold_deg - 5
                              else "info")

        drivers = [
            ("plasma_elapsed_p95_s", p95_elapsed),
            ("wet_theta_p95_deg", theta_p95),
            ("wet_suspect_rate_pct", suspect_rate),
            ("disp_pump_vision_gap_ml", gap),
            ("plasma_refl_ratio", window.get("plasma_refl_ratio", 0.0)),
        ]

        if severity == "info":
            rec = "정상 — ST04→ST05 경과시간 관리 범위 내"
        else:
            rec = (f"플라즈마 처리 후 분주까지 P95 {p95_elapsed:.0f}초 경과 — "
                   f"추정 접촉각 P95 {theta_p95:.0f}°. ")
            if p95_elapsed > 120:
                rec += ("상류 버퍼 체류가 길다. 하류 정지 시 ST04 처리를 함께 중지시키는 "
                        "인터록 검토 필요. 재기동 시 버퍼 체류 개체는 배출 권장. ")
            if window.get("plasma_refl_ratio", 0) > 0.15:
                rec += "RF 반사파 비율 15% 초과 — 정합기 점검. 처리 미달 가능성. "
            if abs(gap) > 0.02:
                rec += "펌프-비전 괴리 동반 — 벽면 잔류로 실충전량 부족 의심"

        return Prediction("P3", "ST04.wettability", None, theta_p95, "deg",
                          0, severity, drivers, rec)

    def validate_against_reality(self, df: pd.DataFrame) -> dict:
        """
        모델 신뢰도 역검증.
        추정 θ와 실제 pump-vision gap의 상관을 본다.
        상관이 유의하면 모델이 물리를 잡고 있는 것이고,
        회귀선에서 gap 허용치에 대응하는 θ를 임계값으로 채택한다.
        """
        d = df[["estimated_contact_angle_deg", "pump_vision_gap_ml"]].dropna()
        if len(d) < 100:
            return {"status": "insufficient", "n": len(d)}

        x = d["estimated_contact_angle_deg"].to_numpy()
        y = d["pump_vision_gap_ml"].to_numpy()
        r = float(np.corrcoef(x, y)[0, 1])
        slope, intercept = np.polyfit(x, y, 1)

        # gap 허용치 0.02 mL에 대응하는 θ
        suggested = float((0.02 - intercept) / slope) if slope > 1e-9 else None

        return {
            "status": "ok",
            "n": len(d),
            "correlation": round(r, 4),
            "slope_ml_per_deg": float(slope),
            "suggested_threshold_deg": (round(suggested, 1)
                                        if suggested and 20 < suggested < 96 else None),
            "verdict": ("모델 유효 — 임계값 채택 가능" if r > 0.3 else
                        "상관 약함 — τ 재캘리브레이션 또는 다른 지배 인자 존재"),
        }


# ══════════════════ P4: 택트 이탈 / 병목 지목 ══════════════════

class TactAnomalyPredictor:
    """
    600 ea/hr 방어용.

    계약 제1조 600 ea/hr + 제2조 택트 6초는 여유가 0인 조합이다.
    6.0초 × 600 = 3600초 = 정확히 1시간이므로, 가동률이 100%가 아닌 이상
    구조적으로 미달한다. 따라서 이 모델의 실질 목적은
    "얼마나 모자라는지"와 "어느 스테이션 때문인지"를 상시 숫자로 제시하는 것이다.
    SAT 협의에서 제작사의 방어 근거가 된다.
    """

    STATION_CYCLE_KEYS = {
        "ST03": "st03_cycle_ms",
        "ST05": "disp_nozzle_down_ms",
    }

    def predict(self, window: dict) -> Prediction:
        tact_mean = window.get("tact_mean_ms", 0.0) or 6000.0
        tact_p95 = window.get("tact_p95_ms", tact_mean)
        run_ratio = window.get("run_ratio", 0.0)
        micro = window.get("micro_stop_count", 0.0)

        # 현 택트·가동률로 달성 가능한 시간당 생산량
        achievable = 3_600_000.0 / tact_mean * (run_ratio / 100.0) if tact_mean > 0 else 0
        shortfall = 600.0 - achievable

        # 병목 지목
        drivers = [
            ("tact_mean_ms", tact_mean),
            ("tact_p95_ms", tact_p95),
            ("run_ratio_pct", run_ratio),
            ("micro_stop_count", micro),
            ("f3_starved_ratio", window.get("f3_starved_ratio", 0.0)),
            ("f1_starved_ratio", window.get("f1_starved_ratio", 0.0)),
        ]

        severity: Severity = ("critical" if shortfall > 60 else
                              "warn" if shortfall > 0 else "info")

        rec_parts = [f"현 조건 달성 가능 생산량 {achievable:.0f} ea/hr (계약 목표 600)"]
        if shortfall > 0:
            needed_tact = 3_600_000.0 / 600.0 * (run_ratio / 100.0)
            rec_parts.append(
                f"목표 달성에 필요한 택트 {needed_tact:.0f} ms — "
                f"계약 명시 6000 ms 대비 {6000 - needed_tact:.0f} ms 단축 필요")
        if micro >= 2:
            rec_parts.append(f"윈도우 내 미세정지 {micro:.0f}회 — 가동률 손실의 주범")
        if window.get("f3_starved_ratio", 0) > window.get("f1_starved_ratio", 0):
            rec_parts.append("결품 기여도는 볼피더③(캡)이 최대 — P2 재밍 예측 함께 확인")

        return Prediction("P4", "LINE.throughput", None, achievable, "ea/hr",
                          60, severity, drivers, " / ".join(rec_parts))


def _norm_sf(z: float) -> float:
    """표준정규 상측확률. scipy 없이 erf 근사."""
    from math import erf, sqrt
    return 0.5 * (1 - erf(z / sqrt(2)))
