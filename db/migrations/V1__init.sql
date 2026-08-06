-- V-STAR MES Platform Database Schema
-- PostgreSQL 16 + TimescaleDB + pgvector

-- Enable extensions
CREATE EXTENSION IF NOT EXISTS timescaledb;
CREATE EXTENSION IF NOT EXISTS vector;
CREATE EXTENSION IF NOT EXISTS pg_trgm;

-- Material lot tracking
CREATE TABLE material_lot (
    id BIGSERIAL PRIMARY KEY,
    lot_no VARCHAR(50) UNIQUE NOT NULL,
    type VARCHAR(20) NOT NULL CHECK (type IN ('BODY', 'VESSEL', 'CAP', 'SOLUTION')),
    supplier VARCHAR(100),
    received_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    expiry_date DATE,
    quantity_received INTEGER,
    quantity_used INTEGER DEFAULT 0,
    quality_status VARCHAR(20) DEFAULT 'PASSED',
    metadata JSONB
);

CREATE INDEX idx_material_lot_type ON material_lot(type);
CREATE INDEX idx_material_lot_received ON material_lot(received_at DESC);

-- Recipe management with versioning
CREATE TABLE recipe (
    id BIGSERIAL PRIMARY KEY,
    recipe_code VARCHAR(50) NOT NULL,
    version INTEGER NOT NULL,
    status VARCHAR(20) NOT NULL DEFAULT 'DRAFT' CHECK (status IN ('DRAFT', 'APPROVED', 'OBSOLETE')),
    target_volume_ml DOUBLE PRECISION NOT NULL,
    plasma_power_w INTEGER,
    plasma_duration_ms INTEGER,
    dispense_speed_ml_s DOUBLE PRECISION,
    cap_torque_nm DOUBLE PRECISION,
    tact_time_ms INTEGER DEFAULT 5400,
    max_plasma_to_dispense_ms INTEGER DEFAULT 180000,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    approved_at TIMESTAMPTZ,
    approved_by VARCHAR(100),
    metadata JSONB,
    UNIQUE(recipe_code, version)
);

-- Prevent updates and deletes on recipe (audit requirement)
CREATE RULE recipe_no_update AS ON UPDATE TO recipe DO INSTEAD NOTHING;
CREATE RULE recipe_no_delete AS ON DELETE TO recipe DO INSTEAD NOTHING;

-- Cartridge unit genealogy
CREATE TABLE cartridge_unit (
    id BIGSERIAL PRIMARY KEY,
    unit_id VARCHAR(50) UNIQUE NOT NULL,
    state VARCHAR(20) NOT NULL DEFAULT 'CREATED',
    body_lot_id BIGINT REFERENCES material_lot(id),
    vessel_lot_id BIGINT REFERENCES material_lot(id),
    cap_lot_id BIGINT REFERENCES material_lot(id),
    solution_lot_id BIGINT REFERENCES material_lot(id),
    recipe_id BIGINT REFERENCES recipe(id),
    started_at TIMESTAMPTZ,
    completed_at TIMESTAMPTZ,
    blister_pack_id VARCHAR(50),
    pocket_index INTEGER CHECK (pocket_index BETWEEN 1 AND 10),
    quality_status VARCHAR(20) DEFAULT 'PENDING',
    reject_reason VARCHAR(200),
    metadata JSONB
);

CREATE INDEX idx_unit_state ON cartridge_unit(state);
CREATE INDEX idx_unit_started ON cartridge_unit(started_at DESC);
CREATE INDEX idx_unit_blister ON cartridge_unit(blister_pack_id);

-- Station measurements (time-series)
CREATE TABLE tag_sample (
    time TIMESTAMPTZ NOT NULL,
    tag_name VARCHAR(100) NOT NULL,
    value DOUBLE PRECISION,
    quality INTEGER DEFAULT 192,
    unit_id VARCHAR(50),
    metadata JSONB
);

-- Convert to hypertable for time-series optimization
SELECT create_hypertable('tag_sample', 'time', chunk_time_interval => interval '1 day');
CREATE INDEX idx_tag_sample_tag_time ON tag_sample(tag_name, time DESC);

-- Plasma treatment records
CREATE TABLE plasma_treatment (
    id BIGSERIAL PRIMARY KEY,
    unit_id VARCHAR(50) NOT NULL REFERENCES cartridge_unit(unit_id),
    station VARCHAR(10) DEFAULT 'ST04',
    power_w INTEGER NOT NULL,
    duration_ms INTEGER NOT NULL,
    dose_computed DOUBLE PRECISION,
    exit_timestamp TIMESTAMPTZ,
    measured_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE INDEX idx_plasma_unit ON plasma_treatment(unit_id);

-- Dispense measurements
CREATE TABLE dispense_measurement (
    id BIGSERIAL PRIMARY KEY,
    unit_id VARCHAR(50) NOT NULL REFERENCES cartridge_unit(unit_id),
    channel INTEGER NOT NULL CHECK (channel BETWEEN 1 AND 5),
    station VARCHAR(10) DEFAULT 'ST05',
    target_ml DOUBLE PRECISION NOT NULL,
    pump_ml DOUBLE PRECISION,
    vision_ml DOUBLE PRECISION,
    entry_timestamp TIMESTAMPTZ,
    plasma_to_dispense_ms INTEGER,
    wettability_angle_deg DOUBLE PRECISION,
    wettability_risk_flag BOOLEAN DEFAULT FALSE,
    temperature_c DOUBLE PRECISION,
    measured_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE INDEX idx_dispense_unit ON dispense_measurement(unit_id);
CREATE INDEX idx_dispense_channel ON dispense_measurement(channel, measured_at DESC);

-- Insert force measurements
CREATE TABLE insert_measurement (
    id BIGSERIAL PRIMARY KEY,
    unit_id VARCHAR(50) NOT NULL REFERENCES cartridge_unit(unit_id),
    station VARCHAR(10) DEFAULT 'ST02',
    peak_force_n DOUBLE PRECISION,
    curve_data DOUBLE PRECISION[],
    anomaly_score DOUBLE PRECISION,
    measured_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

-- Cap feeding measurements  
CREATE TABLE cap_feeding (
    id BIGSERIAL,
    time TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    feeder_index INTEGER NOT NULL CHECK (feeder_index BETWEEN 1 AND 3),
    feed_rate_pct DOUBLE PRECISION,
    vibration_level DOUBLE PRECISION,
    jam_risk_score DOUBLE PRECISION,
    -- TimescaleDB requires the partitioning column in every unique index,
    -- so the surrogate key must be composite with `time`.
    PRIMARY KEY (id, time)
);

SELECT create_hypertable('cap_feeding', 'time', chunk_time_interval => interval '1 hour');

-- OEE and downtime tracking
CREATE TABLE production_event (
    id BIGSERIAL PRIMARY KEY,
    event_type VARCHAR(30) NOT NULL,
    category VARCHAR(30),
    started_at TIMESTAMPTZ NOT NULL,
    ended_at TIMESTAMPTZ,
    duration_seconds INTEGER,
    station VARCHAR(10),
    reason VARCHAR(200),
    operator_comment TEXT,
    metadata JSONB
);

CREATE INDEX idx_event_time ON production_event(started_at DESC);
CREATE INDEX idx_event_type ON production_event(event_type);

-- SAT evaluation snapshots
CREATE TABLE sat_evaluation (
    id BIGSERIAL PRIMARY KEY,
    evaluation_id UUID DEFAULT gen_random_uuid(),
    period_from TIMESTAMPTZ NOT NULL,
    period_to TIMESTAMPTZ NOT NULL,
    threshold_pct DOUBLE PRECISION NOT NULL,
    applies_to VARCHAR(20) NOT NULL,
    warmup_excluded_minutes INTEGER,
    exclude_categories TEXT[],
    total_time_seconds INTEGER NOT NULL,
    available_time_seconds INTEGER NOT NULL,
    performance_time_seconds INTEGER NOT NULL,
    quality_units_produced INTEGER NOT NULL,
    total_units_produced INTEGER NOT NULL,
    availability_pct DOUBLE PRECISION,
    performance_pct DOUBLE PRECISION,
    quality_pct DOUBLE PRECISION,
    oee_pct DOUBLE PRECISION,
    result VARCHAR(10) NOT NULL CHECK (result IN ('PASS', 'FAIL')),
    evaluated_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    evaluated_by VARCHAR(100),
    report_url TEXT,
    metadata JSONB
);

-- Prevent modifications (audit requirement)
CREATE RULE sat_no_update AS ON UPDATE TO sat_evaluation DO INSTEAD NOTHING;
CREATE RULE sat_no_delete AS ON DELETE TO sat_evaluation DO INSTEAD NOTHING;

-- Prediction results
CREATE TABLE prediction_result (
    id BIGSERIAL PRIMARY KEY,
    prediction_type VARCHAR(30) NOT NULL,
    confidence DOUBLE PRECISION,
    risk_score DOUBLE PRECISION,
    drivers JSONB NOT NULL,
    recommendation TEXT NOT NULL,
    model_version VARCHAR(20),
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

-- RAG measurement windows for similarity search
CREATE TABLE measurement_window (
    id BIGSERIAL PRIMARY KEY,
    window_start TIMESTAMPTZ NOT NULL,
    window_end TIMESTAMPTZ NOT NULL,
    feature_vector vector(64) NOT NULL,
    recipe_id BIGINT REFERENCES recipe(id),
    outcome_label VARCHAR(50),
    outcome_severity INTEGER,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE INDEX idx_window_vector ON measurement_window USING ivfflat (feature_vector vector_cosine_ops);

-- Knowledge base for RAG
CREATE TABLE knowledge_document (
    id BIGSERIAL PRIMARY KEY,
    doc_type VARCHAR(30) NOT NULL,
    title VARCHAR(200) NOT NULL,
    content TEXT NOT NULL,
    embedding vector(384),
    source_url TEXT,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE INDEX idx_knowledge_embedding ON knowledge_document USING ivfflat (embedding vector_cosine_ops);

-- Hourly production rollup.
--
-- NOT a TimescaleDB continuous aggregate: those require a hypertable source, and
-- cartridge_unit cannot be one — plasma_treatment, dispense_measurement and
-- insert_measurement all carry FKs to cartridge_unit(unit_id), which hypertables
-- cannot serve as the target of. Genealogy integrity (Constitution V) outranks
-- aggregate performance here, so this stays a plain view and is always fresh.
CREATE VIEW hourly_production AS
SELECT
    time_bucket('1 hour', started_at) AS hour,
    COUNT(*) AS units_produced,
    COUNT(*) FILTER (WHERE quality_status = 'PASSED') AS good_units,
    AVG(EXTRACT(EPOCH FROM (completed_at - started_at))) AS avg_cycle_time_seconds
FROM cartridge_unit
WHERE started_at IS NOT NULL
GROUP BY hour;

-- Create views for common queries
CREATE VIEW latest_unit_status AS
SELECT 
    u.unit_id,
    u.state,
    u.started_at,
    p.dose_computed as plasma_dose,
    d.plasma_to_dispense_ms,
    d.wettability_risk_flag,
    d.pump_ml,
    d.vision_ml
FROM cartridge_unit u
LEFT JOIN plasma_treatment p ON u.unit_id = p.unit_id
LEFT JOIN dispense_measurement d ON u.unit_id = d.unit_id
ORDER BY u.started_at DESC
LIMIT 100;

-- Indexes for performance
CREATE INDEX idx_unit_genealogy ON cartridge_unit(body_lot_id, vessel_lot_id, cap_lot_id, solution_lot_id);
CREATE INDEX idx_tag_sample_unit ON tag_sample(unit_id) WHERE unit_id IS NOT NULL;