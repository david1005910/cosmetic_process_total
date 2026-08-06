-- V-STAR MES + 예측 스키마
-- PostgreSQL 16 + TimescaleDB + pgvector

CREATE EXTENSION IF NOT EXISTS timescaledb;
CREATE EXTENSION IF NOT EXISTS vector;

-- ═══════════════════ 원시 태그 (하이퍼테이블) ═══════════════════
-- 폴링·구독 태그의 시계열. 개체 귀속 계측은 별도 테이블로 간다.

CREATE TABLE tag_sample (
    ts          timestamptz NOT NULL,
    tag_key     text        NOT NULL,
    station     text,
    value       double precision,
    raw_value   text,
    unit_id     text
);
SELECT create_hypertable('tag_sample', 'ts', chunk_time_interval => interval '1 day');
CREATE INDEX ix_tag_key_ts ON tag_sample (tag_key, ts DESC);

-- 원시 태그는 90일 후 압축. 집계는 연속집계로 남긴다.
ALTER TABLE tag_sample SET (timescaledb.compress, timescaledb.compress_segmentby = 'tag_key');
SELECT add_compression_policy('tag_sample', interval '90 days');

-- 1분 연속집계 — 대시보드 조회는 전부 여기를 본다
CREATE MATERIALIZED VIEW tag_1min
WITH (timescaledb.continuous) AS
SELECT time_bucket('1 minute', ts) AS bucket,
       tag_key,
       avg(value) AS avg_value,
       min(value) AS min_value,
       max(value) AS max_value,
       stddev_samp(value) AS sd_value,
       count(*) AS n
FROM tag_sample
GROUP BY bucket, tag_key;

SELECT add_continuous_aggregate_policy('tag_1min',
    start_offset => interval '3 hours',
    end_offset   => interval '1 minute',
    schedule_interval => interval '1 minute');

-- ═══════════════════ 계보 ═══════════════════

CREATE TABLE material_lot (
    id              bigserial PRIMARY KEY,
    lot_no          text UNIQUE NOT NULL,
    type            text NOT NULL CHECK (type IN ('BODY','VESSEL','CAP','SOLUTION')),
    supplier        text,
    supplier_lot_no text,
    received_at     timestamptz,
    expiry_at       timestamptz,
    qc_passed       boolean,
    viscosity_cp    double precision,
    density_g_per_ml double precision,
    ref_temp_c      double precision,
    initial_qty     integer,
    consumed_qty    integer DEFAULT 0
);

CREATE TABLE cartridge_unit (
    unit_id         text PRIMARY KEY,
    body_lot_id     bigint REFERENCES material_lot(id),
    vessel_lot_id   bigint REFERENCES material_lot(id),
    cap_lot_id      bigint REFERENCES material_lot(id),
    solution_lot_id bigint REFERENCES material_lot(id),
    state           text NOT NULL,
    started_at      timestamptz NOT NULL,
    completed_at    timestamptz,
    ng_station      text,
    ng_code         integer,
    blister_pack_id bigint,
    pocket_index    integer,
    recipe_id       text NOT NULL
);
CREATE INDEX ix_unit_started ON cartridge_unit (started_at DESC);
CREATE INDEX ix_unit_state   ON cartridge_unit (state);
CREATE INDEX ix_unit_blister ON cartridge_unit (blister_pack_id, pocket_index);


-- ═══════════════════ 공정 계측 ═══════════════════

CREATE TABLE station_event (
    id            bigserial,
    unit_id       text NOT NULL,
    station       text NOT NULL,
    occurred_at   timestamptz NOT NULL,
    cycle_time_ms integer,
    ok            boolean,
    ng_code       integer,
    PRIMARY KEY (occurred_at, id)
);
SELECT create_hypertable('station_event', 'occurred_at', chunk_time_interval => interval '7 days');
CREATE INDEX ix_evt_unit ON station_event (unit_id);

CREATE TABLE plasma_treatment (
    id                  bigserial PRIMARY KEY,
    unit_id             text NOT NULL,
    rf_forward_w        double precision,
    rf_reflected_w      double precision,
    exposure_time_ms    integer,
    gas_flow_sccm       double precision,
    chamber_pressure_pa double precision,
    electrode_hours     double precision,
    exit_at             timestamptz NOT NULL,
    effective_dose_j    double precision
);
CREATE INDEX ix_plasma_exit ON plasma_treatment (exit_at DESC);
CREATE INDEX ix_plasma_unit ON plasma_treatment (unit_id);

CREATE TABLE dispense_measurement (
    id                          bigserial,
    unit_id                     text NOT NULL,
    channel                     integer NOT NULL CHECK (channel BETWEEN 1 AND 5),
    measured_at                 timestamptz NOT NULL,
    volume_ml                   double precision,
    vision_level_ml             double precision,
    pump_stroke_mm              double precision,
    correction_offset_ml        double precision,
    solution_temp_c             double precision,
    tank_level_pct              double precision,
    nozzle_down_ms              integer,
    plasma_to_dispense_ms       bigint,
    estimated_contact_angle_deg double precision,
    wettability_suspect         boolean DEFAULT false,
    PRIMARY KEY (measured_at, id)
);
SELECT create_hypertable('dispense_measurement', 'measured_at',
                         chunk_time_interval => interval '7 days');
CREATE INDEX ix_disp_ch   ON dispense_measurement (channel, measured_at DESC);
CREATE INDEX ix_disp_unit ON dispense_measurement (unit_id);

-- 채널별 5분 SPC 연속집계
CREATE MATERIALIZED VIEW dispense_spc_5min
WITH (timescaledb.continuous) AS
SELECT time_bucket('5 minutes', measured_at) AS bucket,
       channel,
       count(*) AS n,
       avg(volume_ml) AS mean_ml,
       stddev_samp(volume_ml) AS sd_ml,
       min(volume_ml) AS min_ml,
       max(volume_ml) AS max_ml,
       avg(volume_ml - vision_level_ml) AS mean_gap_ml,
       avg(solution_temp_c) AS mean_temp_c,
       avg(CASE WHEN abs(volume_ml - 2.5) > 0.05 THEN 100.0 ELSE 0 END) AS oos_rate_pct,
       avg(CASE WHEN wettability_suspect THEN 100.0 ELSE 0 END) AS wet_suspect_pct,
       avg(plasma_to_dispense_ms) / 1000.0 AS mean_elapsed_s
FROM dispense_measurement
GROUP BY bucket, channel;

SELECT add_continuous_aggregate_policy('dispense_spc_5min',
    start_offset => interval '1 day',
    end_offset   => interval '5 minutes',
    schedule_interval => interval '5 minutes');

CREATE TABLE press_curve (
    id             bigserial PRIMARY KEY,
    unit_id        text NOT NULL,
    measured_at    timestamptz NOT NULL,
    force_profile  double precision[],
    peak_force_n   double precision,
    final_depth_mm double precision,
    work_mj        double precision,
    shape_distance double precision
);
CREATE INDEX ix_press_ts ON press_curve (measured_at DESC);

CREATE TABLE capping_result (
    id                bigserial PRIMARY KEY,
    unit_id           text NOT NULL,
    measured_at       timestamptz NOT NULL,
    torque_nm         double precision,
    seating_confirmed boolean,
    cap_present       boolean
);
CREATE INDEX ix_cap_ts ON capping_result (measured_at DESC);

-- ═══════════════════ 레시피 (감사추적) ═══════════════════

CREATE TABLE recipe (
    recipe_id                  text PRIMARY KEY,
    product_code               text NOT NULL,
    version                    integer NOT NULL,
    plasma_rf_w                double precision,
    plasma_exposure_ms         integer,
    plasma_gas_sccm            double precision,
    target_volume_ml           double precision DEFAULT 2.500,
    tolerance_ml               double precision DEFAULT 0.050,
    nozzle_down_speed_mm_s     double precision,
    capping_torque_nm          double precision,
    capping_torque_tolerance_nm double precision,
    tact_target_ms             integer DEFAULT 5400,   -- 계약 6000 대비 여유 확보
    max_plasma_to_dispense_ms  bigint,
    approval_state             text NOT NULL DEFAULT 'DRAFT',
    created_by                 text,
    approved_by                text,
    approved_at                timestamptz,
    change_reason              text,
    created_at                 timestamptz DEFAULT now()
);

-- 레시피는 절대 UPDATE 하지 않는다. 변경은 새 버전 INSERT.
CREATE RULE recipe_no_update AS ON UPDATE TO recipe DO INSTEAD NOTHING;

-- ═══════════════════ 정지 이벤트 ═══════════════════

CREATE TABLE downtime_event (
    id                bigserial PRIMARY KEY,
    started_at        timestamptz NOT NULL,
    ended_at          timestamptz,
    station           text,
    reason_code       integer,
    reason_text       text,
    category          text,
    excluded_from_sat boolean DEFAULT false,
    operator_note     text
);
CREATE INDEX ix_dt_start ON downtime_event (started_at DESC);
CREATE INDEX ix_dt_cat   ON downtime_event (category, started_at DESC);

-- 회수(recall) 역추적: 완제품 로트 → 원자재 로트
-- 화장품 CGMP 대응의 핵심. 이 쿼리가 몇 초 만에 나오느냐가 시스템 값어치다.
CREATE VIEW lot_genealogy AS
SELECT u.unit_id, u.blister_pack_id, u.pocket_index, u.completed_at,
       b.lot_no AS body_lot, v.lot_no AS vessel_lot,
       c.lot_no AS cap_lot,  s.lot_no AS solution_lot,
       p.effective_dose_j, p.exit_at AS plasma_exit_at,
       d.volume_ml, d.channel, d.estimated_contact_angle_deg,
       cr.torque_nm
FROM cartridge_unit u
LEFT JOIN material_lot b ON b.id = u.body_lot_id
LEFT JOIN material_lot v ON v.id = u.vessel_lot_id
LEFT JOIN material_lot c ON c.id = u.cap_lot_id
LEFT JOIN material_lot s ON s.id = u.solution_lot_id
LEFT JOIN plasma_treatment p ON p.unit_id = u.unit_id
LEFT JOIN dispense_measurement d ON d.unit_id = u.unit_id
LEFT JOIN capping_result cr ON cr.unit_id = u.unit_id;
