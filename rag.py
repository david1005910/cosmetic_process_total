"""
실계측 RAG (Measurement-Grounded RAG).

일반 문서 RAG와의 차이:
  일반 RAG  — 텍스트 질문 → 문서 청크 검색 → LLM 답변
  실계측 RAG — 현재 계측 벡터 → 과거 유사 구간 검색 → 그 구간의 결과·조치 조회
              → 문서 근거 보강 → LLM이 "근거를 명시한 진단 카드" 생성

핵심 규칙: **LLM은 숫자를 만들지 않는다.**
  확률·수치는 전부 예측 모델과 SQL 집계에서 나오고,
  LLM은 그것을 과거 사례·SOP와 엮어 문장으로 만드는 역할만 한다.
  GMP 환경에서 감사 대응이 되려면 모든 수치에 출처가 있어야 한다.

3중 인덱스
  ① measurement_window  — 30초 윈도우 피처벡터 (pgvector, 64dim)
  ② incident            — 정지·불량 이벤트 + 작업자 조치 + 복구시간
  ③ knowledge           — 매뉴얼, SOP, 계약 사양, 트러블슈팅, 용액 물성표
"""

from __future__ import annotations

import json
import os
from dataclasses import dataclass
from datetime import datetime, timedelta
from typing import Any, Sequence

import numpy as np

TOP_K = 8
OUTCOME_HORIZON = timedelta(minutes=30)


# ═══════════════════════ 검색 결과 타입 ═══════════════════════

@dataclass
class SimilarWindow:
    window_id: int
    window_start: datetime
    similarity: float
    recipe_id: str
    # t+30분 실제 결과
    led_to_downtime: bool
    downtime_category: str | None
    downtime_minutes: float
    oos_rate_after: float
    good_rate_after: float


@dataclass
class IncidentHit:
    incident_id: int
    occurred_at: datetime
    category: str
    station: str
    reason_text: str
    operator_note: str
    recovery_minutes: float
    similarity: float


@dataclass
class KnowledgeHit:
    doc_id: str
    title: str
    section: str
    content: str
    similarity: float


@dataclass
class DiagnosisCard:
    headline: str
    confidence: str                 # high / medium / low
    predictions: list[dict]
    empirical_risk: dict            # 유사 과거 구간의 사후확률
    similar_windows: list[dict]
    past_actions: list[dict]
    sop_references: list[dict]
    narrative: str                  # LLM 생성 (실패해도 나머지는 유효)

    def to_dict(self) -> dict:
        return {
            "headline": self.headline,
            "confidence": self.confidence,
            "predictions": self.predictions,
            "empirical_risk": self.empirical_risk,
            "similar_windows": self.similar_windows,
            "past_actions": self.past_actions,
            "sop_references": self.sop_references,
            "narrative": self.narrative,
        }


# ═══════════════════════ 검색기 ═══════════════════════

class MeasurementRetriever:
    """① 계측 인덱스 — pgvector 코사인 유사도."""

    def __init__(self, conn, mu: np.ndarray, sigma: np.ndarray):
        self.conn = conn
        self.mu, self.sigma = mu, sigma

    def _normalize(self, v: np.ndarray) -> np.ndarray:
        s = np.where(self.sigma <= 1e-9, 1.0, self.sigma)
        return np.clip((v - self.mu) / s, -5, 5)

    def search(self, vector: np.ndarray, recipe_id: str,
               exclude_after: datetime, k: int = TOP_K) -> list[SimilarWindow]:
        """
        같은 레시피의 과거 구간만 검색한다.
        레시피가 다르면 목표 분주량·플라즈마 조건이 달라서 비교 자체가 무의미하다.

        exclude_after: 현재 시점 이후(및 결과가 아직 안 나온 구간)는 제외.
        t+30분 결과를 알아야 하므로 최소 30분 이전 윈도우만 후보다.
        """
        z = self._normalize(vector)
        cutoff = exclude_after - OUTCOME_HORIZON

        sql = """
        SELECT w.id, w.window_start, w.recipe_id,
               1 - (w.vector <=> %s::vector) AS similarity,
               o.led_to_downtime, o.downtime_category,
               o.downtime_minutes, o.oos_rate_after, o.good_rate_after
        FROM measurement_window w
        JOIN window_outcome o ON o.window_id = w.id
        WHERE w.recipe_id = %s
          AND w.window_start < %s
        ORDER BY w.vector <=> %s::vector
        LIMIT %s
        """
        vec_literal = "[" + ",".join(f"{x:.5f}" for x in z) + "]"
        with self.conn.cursor() as cur:
            cur.execute(sql, (vec_literal, recipe_id, cutoff, vec_literal, k))
            rows = cur.fetchall()

        return [SimilarWindow(
            window_id=r[0], window_start=r[1], recipe_id=r[2],
            similarity=float(r[3]), led_to_downtime=bool(r[4]),
            downtime_category=r[5], downtime_minutes=float(r[6] or 0),
            oos_rate_after=float(r[7] or 0), good_rate_after=float(r[8] or 0),
        ) for r in rows]

    @staticmethod
    def empirical_risk(hits: Sequence[SimilarWindow]) -> dict:
        """
        유사 구간들의 실제 결과로부터 경험적 사후확률을 낸다.
        이것이 예측 모델과 독립적인 두 번째 근거다.
        모델과 경험 확률이 크게 어긋나면 그 자체가 경고 신호다.
        """
        if not hits:
            return {"n": 0, "downtime_probability": None, "note": "유사 과거 구간 없음"}

        # 유사도 가중 평균 — 더 비슷한 구간에 더 큰 가중치
        w = np.array([max(0.0, h.similarity) for h in hits])
        if w.sum() <= 0:
            w = np.ones(len(hits))
        w = w / w.sum()

        p_down = float(np.sum(w * np.array([1.0 if h.led_to_downtime else 0.0 for h in hits])))
        oos = float(np.sum(w * np.array([h.oos_rate_after for h in hits])))
        good = float(np.sum(w * np.array([h.good_rate_after for h in hits])))

        cats: dict[str, float] = {}
        for h, wi in zip(hits, w):
            if h.led_to_downtime and h.downtime_category:
                cats[h.downtime_category] = cats.get(h.downtime_category, 0) + float(wi)

        return {
            "n": len(hits),
            "mean_similarity": round(float(np.mean([h.similarity for h in hits])), 4),
            "downtime_probability": round(p_down, 3),
            "expected_oos_rate_pct": round(oos, 3),
            "expected_good_rate_pct": round(good, 2),
            "likely_categories": sorted(
                [{"category": k, "weight": round(v, 3)} for k, v in cats.items()],
                key=lambda x: -x["weight"]),
        }


class IncidentRetriever:
    """② 사건 인덱스 — 계측 유사도 + 텍스트 유사도 하이브리드."""

    def __init__(self, conn, embedder):
        self.conn = conn
        self.embedder = embedder

    def search(self, vector: np.ndarray, query_text: str,
               k: int = 5, alpha: float = 0.6) -> list[IncidentHit]:
        """
        alpha: 계측 유사도 가중치. 나머지가 텍스트 가중치.

        계측 쪽에 더 무게를 두는 이유는, 작업자 코멘트가 짧고 표현이 제각각이라
        텍스트만으로는 같은 현상을 못 묶기 때문이다.
        "캡 걸림", "피더 막힘", "3번 볼 정지" 는 전부 같은 사건인데
        텍스트 임베딩만으로는 거리가 꽤 멀다. 계측 벡터는 이걸 하나로 묶는다.
        """
        text_vec = self.embedder.encode(query_text)
        m_lit = "[" + ",".join(f"{x:.5f}" for x in vector) + "]"
        t_lit = "[" + ",".join(f"{x:.5f}" for x in text_vec) + "]"

        sql = """
        SELECT i.id, i.occurred_at, i.category, i.station,
               i.reason_text, i.operator_note, i.recovery_minutes,
               %s * (1 - (i.measurement_vector <=> %s::vector))
             + %s * (1 - (i.text_vector <=> %s::vector)) AS score
        FROM incident i
        WHERE i.operator_note IS NOT NULL AND length(i.operator_note) > 5
        ORDER BY score DESC
        LIMIT %s
        """
        with self.conn.cursor() as cur:
            cur.execute(sql, (alpha, m_lit, 1 - alpha, t_lit, k))
            rows = cur.fetchall()

        return [IncidentHit(
            incident_id=r[0], occurred_at=r[1], category=r[2], station=r[3],
            reason_text=r[4] or "", operator_note=r[5] or "",
            recovery_minutes=float(r[6] or 0), similarity=float(r[7]),
        ) for r in rows]


class KnowledgeRetriever:
    """③ 지식 인덱스 — 매뉴얼·SOP·계약사양·물성표."""

    def __init__(self, conn, embedder):
        self.conn = conn
        self.embedder = embedder

    def search(self, query_text: str, station: str | None = None,
               k: int = 4) -> list[KnowledgeHit]:
        qv = self.embedder.encode(query_text)
        lit = "[" + ",".join(f"{x:.5f}" for x in qv) + "]"

        sql = """
        SELECT doc_id, title, section, content,
               1 - (embedding <=> %s::vector) AS sim
        FROM knowledge_chunk
        WHERE (%s IS NULL OR station = %s OR station IS NULL)
        ORDER BY embedding <=> %s::vector
        LIMIT %s
        """
        with self.conn.cursor() as cur:
            cur.execute(sql, (lit, station, station, lit, k))
            rows = cur.fetchall()

        return [KnowledgeHit(r[0], r[1], r[2], r[3], float(r[4])) for r in rows]


# ═══════════════════════ 진단 합성 ═══════════════════════

DIAGNOSIS_SYSTEM_PROMPT = """당신은 화장품 카트리지 조립 자동화 라인(V-STAR)의 공정 진단 보조 시스템입니다.

절대 규칙:
1. 숫자를 새로 만들지 마십시오. 제공된 데이터에 있는 수치만 인용합니다.
2. 제공되지 않은 원인이나 조치를 추측하지 마십시오. 근거가 부족하면 "판단 근거 부족"이라고 쓰십시오.
3. 모든 주장에 근거를 병기하십시오. (예측모델 ID, 과거 구간 시각, 사건 번호, SOP 문서명)
4. 현장 작업자가 3줄 안에 이해할 수 있게 쓰십시오. 학술적 설명은 넣지 마십시오.
5. 안전 관련 조치는 절대 임의로 제안하지 마십시오. SOP에 있는 것만 인용합니다.

출력 형식:
[상황] 한 문장
[근거] 불릿 2~4개, 각각 출처 명시
[권고] 불릿 1~3개, 실행 가능한 동작만
"""


class DiagnosisComposer:
    def __init__(self, measurement: MeasurementRetriever,
                 incident: IncidentRetriever,
                 knowledge: KnowledgeRetriever,
                 llm_client=None):
        self.measurement = measurement
        self.incident = incident
        self.knowledge = knowledge
        self.llm = llm_client

    def compose(self, vector: np.ndarray, window: dict, recipe_id: str,
                now: datetime, predictions: list[Any]) -> DiagnosisCard:

        # ── 1. 유사 과거 구간 + 경험적 위험도 ──
        sims = self.measurement.search(vector, recipe_id, now)
        risk = MeasurementRetriever.empirical_risk(sims)

        # ── 2. 가장 심각한 예측을 축으로 질의문 구성 ──
        ranked = sorted(predictions,
                        key=lambda p: {"critical": 0, "warn": 1, "info": 2}[p.severity])
        lead = ranked[0] if ranked else None
        query_text = self._build_query(lead, window, risk)
        station = lead.target.split(".")[0] if lead else None

        # ── 3. 과거 조치 이력 + SOP ──
        incidents = self.incident.search(vector, query_text)
        sops = self.knowledge.search(query_text, station)

        # ── 4. 서술 생성 (실패해도 나머지는 유효) ──
        narrative = self._generate_narrative(
            window, predictions, risk, sims, incidents, sops)

        headline, confidence = self._headline(lead, risk, sims)

        return DiagnosisCard(
            headline=headline,
            confidence=confidence,
            predictions=[p.to_dict() for p in predictions],
            empirical_risk=risk,
            similar_windows=[{
                "window_start": s.window_start.isoformat(),
                "similarity": round(s.similarity, 4),
                "led_to_downtime": s.led_to_downtime,
                "category": s.downtime_category,
                "downtime_minutes": round(s.downtime_minutes, 1),
                "oos_rate_after_pct": round(s.oos_rate_after, 2),
            } for s in sims],
            past_actions=[{
                "incident_id": i.incident_id,
                "occurred_at": i.occurred_at.isoformat(),
                "station": i.station,
                "category": i.category,
                "operator_note": i.operator_note,
                "recovery_minutes": round(i.recovery_minutes, 1),
                "similarity": round(i.similarity, 4),
            } for i in incidents],
            sop_references=[{
                "doc_id": s.doc_id, "title": s.title,
                "section": s.section, "similarity": round(s.similarity, 4),
            } for s in sops],
            narrative=narrative,
        )

    @staticmethod
    def _build_query(lead, window: dict, risk: dict) -> str:
        if lead is None:
            return "라인 정상 가동 중 일반 상태 점검"
        parts = [f"{lead.target} {lead.severity}"]
        if lead.drivers:
            parts += [f"{k} {v:.3f}" for k, v in lead.drivers[:3]]
        if risk.get("likely_categories"):
            parts.append(risk["likely_categories"][0]["category"])
        return " ".join(parts)

    @staticmethod
    def _headline(lead, risk: dict, sims: list[SimilarWindow]) -> tuple[str, str]:
        if lead is None or lead.severity == "info":
            return "정상 가동 — 특이사항 없음", "high"

        p_down = risk.get("downtime_probability")
        n = risk.get("n", 0)
        mean_sim = risk.get("mean_similarity", 0) or 0

        # 신뢰도는 유사 구간의 개수와 유사도로 결정한다.
        # 데이터가 얇을 때 확신에 찬 문장을 뱉으면 신뢰를 잃는다.
        if n >= 6 and mean_sim > 0.9:
            confidence = "high"
        elif n >= 3 and mean_sim > 0.8:
            confidence = "medium"
        else:
            confidence = "low"

        tgt = lead.target
        if p_down is not None and p_down > 0.4:
            return f"{tgt} 경고 — 유사 과거 구간의 {p_down*100:.0f}%가 정지로 이어짐", confidence
        return f"{tgt} {'심각' if lead.severity == 'critical' else '주의'}", confidence

    def _generate_narrative(self, window, predictions, risk, sims, incidents, sops) -> str:
        if self.llm is None:
            return self._fallback_narrative(predictions, risk, incidents)

        payload = {
            "current_window": {k: round(v, 4) for k, v in window.items()
                               if abs(v) > 1e-9},
            "predictions": [p.to_dict() for p in predictions],
            "empirical_risk_from_past_windows": risk,
            "similar_past_windows": [{
                "when": s.window_start.strftime("%m-%d %H:%M"),
                "similarity": round(s.similarity, 3),
                "outcome": ("정지 발생: " + (s.downtime_category or "")
                            if s.led_to_downtime else "정상 지속"),
                "downtime_min": round(s.downtime_minutes, 1),
            } for s in sims[:5]],
            "past_operator_actions": [{
                "when": i.occurred_at.strftime("%m-%d %H:%M"),
                "station": i.station,
                "note": i.operator_note,
                "recovery_min": round(i.recovery_minutes, 1),
            } for i in incidents[:4]],
            "sop_excerpts": [{
                "title": s.title, "section": s.section,
                "content": s.content[:600],
            } for s in sops[:3]],
        }

        try:
            return self.llm.complete(
                system=DIAGNOSIS_SYSTEM_PROMPT,
                user=("아래 데이터로 현장 진단 카드를 작성하십시오.\n\n"
                      + json.dumps(payload, ensure_ascii=False, indent=2)),
                max_tokens=700,
            )
        except Exception as e:
            # LLM은 비필수 경로다. 죽어도 예측 수치와 근거는 그대로 나가야 한다.
            return self._fallback_narrative(predictions, risk, incidents) + \
                f"\n\n(서술 생성 실패: {type(e).__name__} — 수치와 근거는 유효)"

    @staticmethod
    def _fallback_narrative(predictions, risk, incidents) -> str:
        """LLM 없이도 읽을 수 있는 최소 서술. 템플릿 기반."""
        lines = []
        for p in predictions:
            if p.severity == "info":
                continue
            mark = "■" if p.severity == "critical" else "▲"
            val = f"{p.value:.3f} {p.unit}" if p.value is not None else "-"
            prob = f", 확률 {p.probability*100:.0f}%" if p.probability is not None else ""
            lines.append(f"{mark} [{p.model_id}] {p.target}: {val}{prob}")
            lines.append(f"   → {p.recommendation}")

        if risk.get("downtime_probability") is not None:
            lines.append(f"● 유사 과거 구간 {risk['n']}건 중 정지 전이율 "
                         f"{risk['downtime_probability']*100:.0f}% "
                         f"(평균 유사도 {risk.get('mean_similarity', 0):.2f})")

        if incidents:
            i = incidents[0]
            lines.append(f"● 가장 유사한 과거 사건 [{i.occurred_at:%m-%d %H:%M} {i.station}]: "
                         f"{i.operator_note} (복구 {i.recovery_minutes:.0f}분)")

        return "\n".join(lines) if lines else "정상 가동 — 특이사항 없음"


# ═══════════════════════ 인덱싱 (배치) ═══════════════════════

def index_window(conn, fw, outcome: dict | None = None) -> int:
    """윈도우 벡터 저장. outcome은 30분 후 배치 잡이 채운다."""
    lit = "[" + ",".join(f"{x:.5f}" for x in fw.vector) + "]"
    with conn.cursor() as cur:
        cur.execute("""
            INSERT INTO measurement_window
                (window_start, window_end, recipe_id, vector, raw)
            VALUES (%s, %s, %s, %s::vector, %s)
            RETURNING id
        """, (fw.window_start, fw.window_end, fw.recipe_id, lit,
              json.dumps(fw.raw)))
        wid = cur.fetchone()[0]

        if outcome:
            cur.execute("""
                INSERT INTO window_outcome
                    (window_id, led_to_downtime, downtime_category,
                     downtime_minutes, oos_rate_after, good_rate_after)
                VALUES (%s, %s, %s, %s, %s, %s)
            """, (wid, outcome["led_to_downtime"], outcome.get("downtime_category"),
                  outcome.get("downtime_minutes", 0), outcome.get("oos_rate_after", 0),
                  outcome.get("good_rate_after", 100)))
    conn.commit()
    return wid


def backfill_outcomes(conn, horizon: timedelta = OUTCOME_HORIZON) -> int:
    """
    결과 미확정 윈도우에 t+30분 실제 결과를 채운다.
    이것이 RAG의 학습 신호다 — 라벨링 없이 자동으로 쌓인다.
    """
    sql = """
    INSERT INTO window_outcome
        (window_id, led_to_downtime, downtime_category,
         downtime_minutes, oos_rate_after, good_rate_after)
    SELECT w.id,
           COALESCE(d.cnt, 0) > 0,
           d.top_category,
           COALESCE(d.total_min, 0),
           COALESCE(q.oos_rate, 0),
           COALESCE(q.good_rate, 100)
    FROM measurement_window w
    LEFT JOIN LATERAL (
        SELECT count(*) AS cnt,
               sum(extract(epoch from (ended_at - started_at)))/60 AS total_min,
               (array_agg(category ORDER BY (ended_at - started_at) DESC))[1] AS top_category
        FROM downtime_event
        WHERE started_at >= w.window_end
          AND started_at <  w.window_end + %s
    ) d ON true
    LEFT JOIN LATERAL (
        SELECT avg(CASE WHEN abs(volume_ml - 2.5) > 0.05 THEN 100.0 ELSE 0 END) AS oos_rate,
               avg(CASE WHEN wettability_suspect THEN 0.0 ELSE 100.0 END) AS good_rate
        FROM dispense_measurement
        WHERE measured_at >= w.window_end
          AND measured_at <  w.window_end + %s
    ) q ON true
    WHERE w.window_end + %s <= now()
      AND NOT EXISTS (SELECT 1 FROM window_outcome o WHERE o.window_id = w.id)
    """
    with conn.cursor() as cur:
        cur.execute(sql, (horizon, horizon, horizon))
        n = cur.rowcount
    conn.commit()
    return n
