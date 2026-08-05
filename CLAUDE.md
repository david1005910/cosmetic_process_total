# CLAUDE.md

This file provides guidance to Claude Code (claude.ai/code) when working with code in this repository.

## Project Overview

V-STAR MES Platform - Upper-level software for V-STAR cartridge assembly automation line between ㈜Rapibu and Bruin. Implements individual unit genealogy tracking, channel-specific SPC, SAT determination, and RAG-based predictive diagnostics.

## Core Architecture

```
L4  Next.js 14        Line board, Channel SPC, Lot tracking, SAT determination
      ↕ REST + SSE   
L3  FastAPI           P1~P4 predictions + measurement RAG triple index
      ↕ SQL
L2  Spring Boot       Unit assembly, Genealogy seal, Recipe, OEE, SAT determination  
      ↕ Kafka        PostgreSQL + TimescaleDB + pgvector
L1  Spring Boot       OPC UA collection, Unit snapshots, Spill buffer
      ↕ OPC UA
L0  PLC + Servo       Real-time control (NO Java allowed)
```

## Critical Development Commands

```bash
# Service orchestration
docker compose up -d                    # Start all services
docker compose stop plc-simulator       # Stop simulator when connecting to real PLC
docker compose logs -f [service]        # View service logs
docker compose exec postgres psql -U vstar -d vstar  # Database shell

# Verification
./verify-acceptance.sh                  # Run acceptance criteria AC-1 to AC-10

# Scenario injection for testing
curl -X POST localhost:4841/scenario -d '{"type":"cap_jam","atMinute":40}'
curl -X POST localhost:4841/scenario -d '{"type":"downstream_stop","minutes":3}'
curl -X POST localhost:4841/scenario -d '{"type":"dispense_drift","channel":3,"ratePerMin":0.0015}'
```

## Critical Rules - MUST Follow

1. **Real-time Control Boundary (Constitution I)**: NEVER write Java/Python/JavaScript for millisecond-level control. Only PLC handles real-time operations.

2. **Append-Only Measurements (Constitution III)**: NEVER UPDATE or DELETE measurement/event/judgment tables. Use DB rules to enforce.

3. **LLM Number Generation (Constitution IV)**: LLMs MUST NOT generate numbers. All probabilities/values come from deterministic models and SQL.

4. **Wettability Timing**: In `UnitAssembler.handleSt05`, call `wettability.annotate()` BEFORE `dispense.save()`. Wrong order = all wettability fields NULL.

5. **Channel Independence (Constitution VI)**: Handle 5 channels separately, never aggregate into single control chart.

## Service-Specific Notes

### Edge Gateway (L1)
- Spring Boot + Eclipse Milo OPC UA client
- Local spill buffer at `/var/spill` (persistent volume required)
- Only write to PLC: recipe parameter download

### MES Core (L2)  
- Spring Boot + JPA + Flyway
- Key services: PlasmaWettabilityService, SatAndSpcService, UnitAssembler
- SAT threshold configurable via environment variables

### Prediction Service (L3)
- Python 3.11 + FastAPI + LightGBM + lifelines
- 64-dim window vectors, feature order fixed in `features.py`
- Automatic labeling via `backfill_outcomes` every 5 minutes

### Dashboard (L4)
- Next.js 14 + TypeScript
- SSE connection for real-time updates
- Critical component: LineBoard.tsx

## Task Management

Tasks are tracked in `tasks.md` with T001-T104. Use task numbers when implementing.
- `[P]` = Parallel executable
- `[G]` = Gate task (must pass before next phase)

Current phases:
- Phase 0: Tag interface confirmation (T001-T009) 🔴 URGENT
- Phase 1: Collection pipeline (T010-T032)
- Phase 2: MES Core (T033-T060)
- Phase 3: Dashboard/SAT (T061-T074)
- Phase 4: Prediction models (T075-T086)
- Phase 5: Calibration/RAG (T087-T104)

## Contract Critical Items

### Immediate Actions Required
1. **Tag Interface** (Phase 0): Must be confirmed within contract clause 5 stage 1 (3 weeks)
2. **SAT Criteria** (NC-2~NC-5): Define 98.7% metric (availability/yield/OEE)
3. **Takt Time**: Design takt 5.4-5.5s needed for 600 ea/hr at 92% availability

## Database Migrations

- Flyway migrations in `db/migrations/`
- TimescaleDB hypertables for time-series data
- pgvector for RAG similarity search
- DB rules enforce append-only for audit tables

## Environment Variables

Key configurations in `.env`:
- `OPCUA_ENDPOINT`: PLC connection (default: simulator)
- `SAT_THRESHOLD_PCT`: SAT pass criteria (default: 98.7)
- `DB_PASSWORD`: PostgreSQL password
- `ANTHROPIC_API_KEY`: For LLM integration (optional)

## Testing Without Real Equipment

PLC simulator runs on port 4840/4841, provides full protocol testing with scenario injection. Switch to real PLC by changing `OPCUA_ENDPOINT` only - no code changes needed.

## Constitution Compliance

All code must pass Constitution Check (C1-C10) before phase completion. Document violations in `plan.md` Complexity Tracking section with justification and approval.