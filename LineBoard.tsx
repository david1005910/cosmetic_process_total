'use client';

/**
 * V-STAR 라인 보드 — 현장 제어실 상시 표출용.
 *
 * 설계 의도
 *  이 화면은 3미터 떨어진 벽걸이 모니터에서 읽힌다. 마우스를 쓰는 사람이 없다.
 *  따라서 (1) 지금 이상이 있는가 (2) 어느 스테이션인가 (3) 무엇을 하면 되는가
 *  세 가지만 크게 보이면 되고, 나머지는 전부 조용해야 한다.
 *
 *  화면의 축은 ST01→ST07 공정 스파인이다. 라인의 물리적 순서를 그대로
 *  화면 순서로 쓰면 작업자가 좌표 변환을 안 해도 된다.
 *  가장 큰 계기는 ST04→ST05 경과시간이다 — 이 라인에서 가장 놓치기 쉬운
 *  품질 변수이고, 숫자로 안 보여주면 아무도 신경 쓰지 않는다.
 */

import { useEffect, useMemo, useRef, useState } from 'react';

type Severity = 'info' | 'warn' | 'critical';

interface Prediction {
  model_id: string;
  target: string;
  probability: number | null;
  value: number | null;
  unit: string;
  horizon_min: number;
  severity: Severity;
  drivers: { feature: string; contribution: number }[];
  recommendation: string;
}

interface DiagnosisCard {
  headline: string;
  confidence: 'high' | 'medium' | 'low';
  predictions: Prediction[];
  empirical_risk: {
    n: number;
    mean_similarity?: number;
    downtime_probability: number | null;
    expected_oos_rate_pct?: number;
    likely_categories?: { category: string; weight: number }[];
  };
  similar_windows: {
    window_start: string;
    similarity: number;
    led_to_downtime: boolean;
    category: string | null;
    downtime_minutes: number;
  }[];
  past_actions: {
    incident_id: number;
    occurred_at: string;
    station: string;
    operator_note: string;
    recovery_minutes: number;
  }[];
  sop_references: { doc_id: string; title: string; section: string }[];
  narrative: string;
}

const STATIONS = [
  { id: 'ST01', name: '바디 공급', sub: '볼피더 ①' },
  { id: 'ST02', name: '용기 조립', sub: '압입 · 검사' },
  { id: 'ST03', name: '회전 이재', sub: '90°' },
  { id: 'ST04', name: '플라즈마', sub: '살균 · 친수화' },
  { id: 'ST05', name: '분주', sub: '5ch · 2.5 mL' },
  { id: 'ST06', name: '캡핑', sub: '볼피더 ③' },
  { id: 'ST07', name: '블리스터', sub: '10ch 배출' },
];

const SEV_RANK: Record<Severity, number> = { critical: 0, warn: 1, info: 2 };

export default function LineBoard() {
  const [card, setCard] = useState<DiagnosisCard | null>(null);
  const [connected, setConnected] = useState(false);
  const [lastUpdate, setLastUpdate] = useState<Date | null>(null);
  const esRef = useRef<EventSource | null>(null);

  useEffect(() => {
    const es = new EventSource('/api/pred/diagnosis/stream');
    esRef.current = es;
    es.onopen = () => setConnected(true);
    es.onerror = () => setConnected(false);
    es.onmessage = (e) => {
      try {
        setCard(JSON.parse(e.data));
        setLastUpdate(new Date());
      } catch {
        /* 잘린 프레임 무시 — 다음 윈도우에 복구된다 */
      }
    };
    return () => es.close();
  }, []);

  /** 스테이션별 최악 심각도. 스파인 색상을 결정한다. */
  const stationSeverity = useMemo(() => {
    const map: Record<string, Severity> = {};
    STATIONS.forEach((s) => (map[s.id] = 'info'));
    card?.predictions.forEach((p) => {
      const st = p.target.split('.')[0];
      if (map[st] !== undefined && SEV_RANK[p.severity] < SEV_RANK[map[st]]) {
        map[st] = p.severity;
      }
    });
    return map;
  }, [card]);

  const lead = useMemo(() => {
    if (!card) return null;
    const sorted = [...card.predictions].sort(
      (a, b) => SEV_RANK[a.severity] - SEV_RANK[b.severity],
    );
    return sorted[0]?.severity === 'info' ? null : sorted[0];
  }, [card]);

  const throughput = card?.predictions.find((p) => p.model_id === 'P4');
  const wettability = card?.predictions.find((p) => p.model_id === 'P3');
  const elapsed = wettability?.drivers.find(
    (d) => d.feature === 'plasma_elapsed_p95_s',
  )?.contribution;

  return (
    <div className="board">
      <style jsx global>{`
        @import url('https://fonts.googleapis.com/css2?family=IBM+Plex+Mono:wght@400;500;600&family=Archivo:wght@500;600;700&display=swap');

        .board {
          min-height: 100vh;
          background: var(--ground);
          color: var(--ink);
          font-family: 'IBM Plex Mono', ui-monospace, monospace;
          padding: 20px 24px 32px;
        }

        .masthead {
          display: flex;
          align-items: baseline;
          gap: 16px;
          border-bottom: 1px solid var(--rule);
          padding-bottom: 12px;
        }
        .masthead h1 {
          font-family: Archivo, system-ui, sans-serif;
          font-weight: 700;
          font-size: 19px;
          letter-spacing: 0.06em;
          margin: 0;
          text-transform: uppercase;
        }
        .masthead .sub {
          font-size: 11px;
          color: var(--ink-dim);
          letter-spacing: 0.14em;
          text-transform: uppercase;
        }
        .masthead .right {
          margin-left: auto;
          display: flex;
          gap: 18px;
          align-items: center;
          font-size: 11px;
          color: var(--ink-dim);
        }

        .link-dot {
          width: 7px; height: 7px; border-radius: 50%;
          display: inline-block; margin-right: 6px;
          background: var(--ok);
        }
        .link-dot.down { background: var(--crit); }

        /* ── 공정 스파인 ── */
        .spine {
          display: grid;
          grid-template-columns: repeat(7, 1fr);
          gap: 2px;
          margin: 24px 0 8px;
        }
        .stn {
          position: relative;
          background: var(--panel);
          border-top: 3px solid var(--rule);
          padding: 14px 12px 16px;
        }
        .stn[data-sev='warn'] { border-top-color: var(--warn); }
        .stn[data-sev='critical'] { border-top-color: var(--crit); }
        .stn .id {
          font-family: Archivo, sans-serif;
          font-weight: 600;
          font-size: 11px;
          letter-spacing: 0.16em;
          color: var(--ink-dim);
        }
        .stn[data-sev='warn'] .id { color: var(--warn); }
        .stn[data-sev='critical'] .id { color: var(--crit); }
        .stn .nm {
          font-family: Archivo, sans-serif;
          font-weight: 600;
          font-size: 15px;
          margin-top: 4px;
        }
        .stn .sb { font-size: 10.5px; color: var(--ink-dim); margin-top: 2px; }
        .stn::after {
          content: '';
          position: absolute;
          right: -2px; top: 50%;
          width: 2px; height: 1px;
          background: var(--rule);
        }

        /* ── 경과시간 계기 (시그니처) ── */
        .gauge {
          grid-column: 4 / 6;
          background: linear-gradient(180deg, rgba(79,195,217,0.07), transparent);
          border: 1px solid var(--rule);
          border-top: none;
          padding: 12px 16px 14px;
          display: flex;
          align-items: baseline;
          gap: 14px;
        }
        .gauge .lbl {
          font-size: 10px;
          letter-spacing: 0.14em;
          text-transform: uppercase;
          color: var(--ink-dim);
          max-width: 130px;
          line-height: 1.5;
        }
        .gauge .val {
          font-size: 42px;
          font-weight: 600;
          font-variant-numeric: tabular-nums;
          color: var(--data);
          line-height: 1;
        }
        .gauge .val.hot { color: var(--warn); }
        .gauge .val.crit { color: var(--crit); }
        .gauge .unit { font-size: 14px; color: var(--ink-dim); margin-left: 2px; }

        /* ── 본문 ── */
        .grid {
          display: grid;
          grid-template-columns: 1.35fr 1fr;
          gap: 20px;
          margin-top: 24px;
        }
        .panel {
          background: var(--panel);
          border: 1px solid var(--rule);
          padding: 16px 18px 18px;
        }
        .panel h2 {
          font-family: Archivo, sans-serif;
          font-size: 11px;
          letter-spacing: 0.16em;
          text-transform: uppercase;
          color: var(--ink-dim);
          margin: 0 0 14px;
          font-weight: 600;
        }

        .headline {
          font-family: Archivo, sans-serif;
          font-size: 20px;
          font-weight: 600;
          line-height: 1.35;
          margin-bottom: 6px;
        }
        .headline.warn { color: var(--warn); }
        .headline.critical { color: var(--crit); }
        .conf {
          font-size: 10.5px;
          letter-spacing: 0.1em;
          text-transform: uppercase;
          color: var(--ink-dim);
        }

        .rec {
          margin-top: 14px;
          padding: 12px 14px;
          border-left: 2px solid var(--data);
          background: rgba(79,195,217,0.06);
          font-size: 13px;
          line-height: 1.65;
        }

        .narrative {
          margin-top: 16px;
          font-size: 12.5px;
          line-height: 1.75;
          white-space: pre-wrap;
          color: var(--ink-dim);
          border-top: 1px solid var(--rule);
          padding-top: 14px;
        }

        table { width: 100%; border-collapse: collapse; font-size: 12px; }
        th {
          text-align: left;
          font-weight: 500;
          color: var(--ink-dim);
          font-size: 10px;
          letter-spacing: 0.1em;
          text-transform: uppercase;
          padding-bottom: 8px;
          border-bottom: 1px solid var(--rule);
        }
        td {
          padding: 7px 0;
          border-bottom: 1px solid rgba(38,51,65,0.5);
          font-variant-numeric: tabular-nums;
        }
        td.num { text-align: right; }
        .sev-dot {
          display: inline-block;
          width: 6px; height: 6px;
          border-radius: 50%;
          margin-right: 7px;
          background: var(--ink-dim);
        }
        .sev-dot.warn { background: var(--warn); }
        .sev-dot.critical { background: var(--crit); }

        .evidence { font-size: 12px; line-height: 1.7; }
        .evidence li { margin-bottom: 9px; list-style: none; }
        .evidence .when {
          color: var(--data);
          font-size: 11px;
          letter-spacing: 0.04em;
        }
        .evidence ul { padding: 0; margin: 0; }

        .empty {
          color: var(--ink-dim);
          font-size: 12.5px;
          padding: 28px 0;
          text-align: center;
        }

        @media (prefers-reduced-motion: no-preference) {
          .stn[data-sev='critical'] { animation: pulse 2.4s ease-in-out infinite; }
          @keyframes pulse {
            0%, 100% { border-top-color: var(--crit); }
            50% { border-top-color: rgba(224,90,79,0.35); }
          }
        }

        @media (max-width: 1100px) {
          .grid { grid-template-columns: 1fr; }
          .spine { grid-template-columns: repeat(4, 1fr); }
          .gauge { grid-column: 1 / -1; }
        }
      `}</style>

      <header className="masthead">
        <h1>V-STAR Line Board</h1>
        <span className="sub">카트리지 조립 자동화 · 라피부</span>
        <div className="right">
          <span>
            <span className={`link-dot ${connected ? '' : 'down'}`} />
            {connected ? '수집 정상' : '수집 끊김'}
          </span>
          <span>
            택트 {fmt(throughput?.drivers.find((d) => d.feature === 'tact_mean_ms')?.contribution, 0)} ms
          </span>
          <span>
            생산 {fmt(throughput?.value, 0)} / 600 ea·h
          </span>
          <span>{lastUpdate ? lastUpdate.toLocaleTimeString('ko-KR') : '—'}</span>
        </div>
      </header>

      {/* 공정 스파인 — 라인의 물리적 순서 그대로 */}
      <div className="spine">
        {STATIONS.map((s) => (
          <div key={s.id} className="stn" data-sev={stationSeverity[s.id]}>
            <div className="id">{s.id}</div>
            <div className="nm">{s.name}</div>
            <div className="sb">{s.sub}</div>
          </div>
        ))}
      </div>

      {/* 시그니처 계기: ST04 → ST05 경과시간 */}
      <div className="spine" style={{ marginTop: 0 }}>
        <div className="gauge">
          <div className="lbl">
            플라즈마 처리 후
            <br />
            분주까지 경과 P95
          </div>
          <div>
            <span
              className={`val ${
                (elapsed ?? 0) > 180 ? 'crit' : (elapsed ?? 0) > 60 ? 'hot' : ''
              }`}
            >
              {fmt(elapsed, 0)}
            </span>
            <span className="unit">s</span>
          </div>
          <div className="lbl" style={{ maxWidth: 200 }}>
            추정 접촉각 P95 {fmt(wettability?.value, 0)}°
            <br />
            젖음성 의심률{' '}
            {fmt(
              wettability?.drivers.find((d) => d.feature === 'wet_suspect_rate_pct')
                ?.contribution,
              1,
            )}
            %
          </div>
        </div>
      </div>

      <div className="grid">
        {/* 좌: 진단 */}
        <section className="panel">
          <h2>현재 진단</h2>
          {!card ? (
            <div className="empty">데이터 수신 대기 중</div>
          ) : (
            <>
              <div className={`headline ${lead?.severity ?? ''}`}>{card.headline}</div>
              <div className="conf">
                신뢰도 {card.confidence}
                {card.empirical_risk.n > 0 && (
                  <>
                    {' · '}유사 과거 구간 {card.empirical_risk.n}건
                    {card.empirical_risk.downtime_probability !== null && (
                      <>
                        {' · '}정지 전이율{' '}
                        {(card.empirical_risk.downtime_probability * 100).toFixed(0)}%
                      </>
                    )}
                  </>
                )}
              </div>

              {lead && <div className="rec">{lead.recommendation}</div>}
              {card.narrative && <div className="narrative">{card.narrative}</div>}
            </>
          )}
        </section>

        {/* 우: 예측 테이블 + 근거 */}
        <div style={{ display: 'grid', gap: 20 }}>
          <section className="panel">
            <h2>예측</h2>
            <table>
              <thead>
                <tr>
                  <th>대상</th>
                  <th className="num">값</th>
                  <th className="num">확률</th>
                </tr>
              </thead>
              <tbody>
                {(card?.predictions ?? [])
                  .filter((p) => p.severity !== 'info')
                  .concat(
                    (card?.predictions ?? []).filter((p) => p.severity === 'info').slice(0, 3),
                  )
                  .map((p) => (
                    <tr key={p.target}>
                      <td>
                        <span className={`sev-dot ${p.severity}`} />
                        {p.target}
                      </td>
                      <td className="num">
                        {fmt(p.value, p.unit === 'mL' ? 3 : 0)} {p.unit}
                      </td>
                      <td className="num">
                        {p.probability === null ? '—' : `${(p.probability * 100).toFixed(0)}%`}
                      </td>
                    </tr>
                  ))}
              </tbody>
            </table>
          </section>

          <section className="panel">
            <h2>과거 실계측 근거</h2>
            <div className="evidence">
              {card?.past_actions?.length ? (
                <ul>
                  {card.past_actions.slice(0, 3).map((a) => (
                    <li key={a.incident_id}>
                      <span className="when">
                        {new Date(a.occurred_at).toLocaleString('ko-KR', {
                          month: '2-digit',
                          day: '2-digit',
                          hour: '2-digit',
                          minute: '2-digit',
                        })}{' '}
                        {a.station}
                      </span>
                      <br />
                      {a.operator_note}
                      <span style={{ color: 'var(--ink-dim)' }}>
                        {' '}
                        · 복구 {a.recovery_minutes.toFixed(0)}분
                      </span>
                    </li>
                  ))}
                </ul>
              ) : (
                <div className="empty">유사 사례 없음</div>
              )}

              {card?.sop_references?.length ? (
                <div style={{ marginTop: 14, paddingTop: 12, borderTop: '1px solid var(--rule)' }}>
                  {card.sop_references.slice(0, 2).map((s) => (
                    <div key={s.doc_id} style={{ fontSize: 11.5, color: 'var(--ink-dim)' }}>
                      {s.title} — {s.section}
                    </div>
                  ))}
                </div>
              ) : null}
            </div>
          </section>
        </div>
      </div>
    </div>
  );
}

function fmt(v: number | null | undefined, digits = 1): string {
  if (v === null || v === undefined || !isFinite(v)) return '—';
  return v.toFixed(digits);
}
