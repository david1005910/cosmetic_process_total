# CLAUDE.md

This file provides guidance to Claude Code (claude.ai/code) when working with code in this repository.

## Project Overview

V-STAR MES Platform — upper-level software for the V-STAR cartridge assembly automation line (㈜라피부 ↔ Bruin). Individual-unit genealogy tracking, per-channel SPC, contractual SAT determination, and measurement-grounded RAG predictive diagnostics.

Primary docs are Korean: `README.md` (design rationale), `constitution.md` (10 binding principles), `tasks.md` (T001–T104 with phase gates). Code comments in the root-level reference files are Korean; the service-tree code is English.

## Repository Layout — Read This First

**There are two parallel, non-identical implementations of the same components.** Knowing which you are looking at is the single most important orientation fact here.

| Root file (reference) | Service-tree file (built) |
|---|---|
| `UnitAssembler.java` (299 L) | `mes-core/src/main/java/kr/bruin/vstar/mes/ingest/UnitAssembler.java` (237 L) |
| `PlasmaWettabilityService.java` | `mes-core/.../service/PlasmaWettabilityService.java` |
| `TagCatalog.java`, `LocalSpillBuffer.java` | `edge-gateway/src/main/java/kr/bruin/vstar/edge/...` |
| `predictors.py` (373 L) | `prediction-service/app/models/predictors.py` (423 L) |
| `simulator.py` (466 L) | `tools/plc-simulator/simulator.py` (479 L) |
| `LineBoard.tsx` (533 L) | `dashboard/app/components/LineBoard.tsx` (343 L) |
| `V1__core.sql` (237 L) | `db/migrations/V1__init.sql` (267 L) |
| `SatReportService.java`, `rag.py`, `llm.py` | **no service-tree counterpart yet** |

- **Root files** are the original spec-kit deliverable: richer, heavily documented in Korean, and they carry the design reasoning (e.g. `rag.py`'s triple-index contract, `llm.py`'s Ollama fallback). They are *not* on any build path.
- **Service-tree files** are what `docker compose build` and CI actually compile. They use Lombok and a different package layout (`domain.*`/`repository.*` vs the root files' `domain.Entities.*`/`repo.Repositories.*`).

When implementing something, port from the root reference file into the service tree — do not assume the service tree already contains the documented behavior. When the two disagree on intent, the root file plus `constitution.md` wins.

## Known Gaps (do not assume these exist)

The service tree does **not** currently build or boot end-to-end. Before adding features, check whether the piece you need is one of these:

- **mes-core / edge-gateway**: no `@SpringBootApplication` main class, no `src/main/resources/application.yml`. Many repositories referenced by `UnitAssembler` (`PlasmaTreatmentRepository`, `DispenseMeasurementRepository`, `InsertMeasurementRepository`) do not exist — only `CartridgeUnitRepository` does. No Flyway migration directory inside `mes-core`; schema is applied by Postgres initdb from `db/migrations/`.
- **prediction-service**: `app/main.py` imports `app.training.rag`, `app.api.schemas`, and `app.database` — none of which exist. `app/training/` and `app/api/` are absent entirely. Root `rag.py`/`llm.py` are the unmoved sources for the first of these.
- **dashboard**: no `next.config.js`, `tsconfig.json`, `tailwind.config.js`, or `postcss.config.js`; no `app/page.tsx`. `npm run build` will not succeed as-is.
- **db/seed/**: empty, so `make seed-knowledge` has no RAG knowledge source.
- **`.gitignore` ignores `*.sql` (line 77)**, so `db/migrations/V1__init.sql` and `V1__core.sql` are untracked. Any schema change must be force-added (`git add -f`) or the ignore rule narrowed — otherwise migrations silently never reach the repo.
- **API path drift**: `verify-acceptance.sh` and `tests/test_integration.py` call `/api/v1/spc/dispense`, `/api/v1/sat/evaluate`, `/api/v1/trace/...`. Only `TraceController` uses `/api/v1`; `SPCController` is `/api/spc`, `SATController` is `/api/sat-report`, `UnitController` is `/api/units`. Acceptance checks AC-8 and AC-9 cannot pass until this is reconciled — pick `/api/v1/*` to match the contract, not the controllers.

## Commands

```bash
# Stack (Makefile wraps docker-compose)
make up                      # cp .env.example .env, start everything
make topics                  # create Kafka/Redpanda topics
make seed-knowledge          # seed RAG knowledge index
make down / make clean       # stop / stop + drop volumes and spill/
make logs-mes                # also logs-edge, logs-prediction, logs-dashboard, logs-sim
make db-shell                # psql -U vstar -d vstar
make sim                     # PLC simulator only (OPC UA 4840, HTTP control 4841)
make verify                  # AC-1..AC-10 acceptance script
make tag-spec                # generate docs/tag-interface-spec.md from TagCatalog

# Per-service builds (run from the service dir)
mvn -f mes-core/pom.xml clean package        # Spring Boot 3.1.5, Java 17
mvn -f edge-gateway/pom.xml clean package    # + Eclipse Milo OPC UA SDK
cd dashboard && npm install && npm run dev   # Next.js 14, port 3000
cd prediction-service && pip install -r requirements.txt && uvicorn app.main:app --reload

# Tests
cd prediction-service && pytest --cov=app          # what CI runs
pytest tests/test_integration.py -k test_simulator_status   # single test (needs stack up)
pytest tests/test_integration.py::TestAcceptanceCriteria    # one class
mvn -f mes-core/pom.xml test                        # no test sources yet
```

Ports: dashboard 3000, Grafana 3001 (admin/admin), mes-core 8080, prediction 8000, edge-gateway 8081, Postgres 5432, Redpanda 9092, simulator 4840 (OPC UA) / 4841 (HTTP).

`tests/test_integration.py` and `verify-acceptance.sh` both assume a **running stack** with the simulator producing units; they are not unit tests.

## Architecture

```
L4  Next.js 14        Line board, per-channel SPC, lot trace, SAT report
      ↕ REST + SSE    (browser never calls upper services directly)
L3  FastAPI           P1~P4 predictors + measurement RAG triple index
      ↕ SQL
L2  Spring Boot       Unit assembly, genealogy seal, recipe, OEE, SAT
      ↕ Kafka         PostgreSQL 16 + TimescaleDB + pgvector
L1  Spring Boot       OPC UA collection, unit snapshots, spill buffer
      ↕ OPC UA
L0  PLC + servo       Real-time control — NO Java/Python/JS ever
```

Three design decisions that explain most of the code (full rationale in `README.md`):

1. **Index-trigger synchronous collection.** At 5.4 s takt, polling ST02 and ST05 independently returns values belonging to *different* units. The PLC latches all station values on index-done; `OpcUaCollector.onIndexDone` reads that snapshot whole and publishes it as one `vstar.unit.snapshot` Kafka message. `UnitAssembler` reassembles it into a unit. Without this, unit attribution is a guess and audits fail.

2. **Plasma wettability physics.** Surface hydrophilicity decays after ST04: `θ(t) = θ∞ − (θ∞ − θ₀)·exp(−t/τ)`, `θ₀ = a − b·ln(1 + dose/c)`. Per-unit `plasma_to_dispense_ms` drives θ estimation (`PlasmaWettabilityService`); parameters come from `WETTABILITY_*` env vars. Validation is *inverse* — contact angle can't be measured on-line, so `GET /validate/wettability` correlates estimated θ against the actual pump-vision gap, and the threshold is read off that regression.

3. **Measurement-grounded RAG.** Current 30 s window → 64-dim vector → pgvector similarity search over `measurement_window` → those windows' actual t+30 min outcomes → empirical posterior; then the incident index for past actions and the knowledge index for SOPs. Labels are generated automatically by `backfill_outcomes` (POST `/backfill/outcomes`, ~5 min cadence), never by hand past the first month.

### Data model highlights (`db/migrations/V1__init.sql`)

- Hypertables: `tag_sample` (1-day chunks), `cap_feeding` (1-hour chunks).
- ivfflat vector indexes on `measurement_window.feature_vector` and `knowledge_document.embedding`.
- Append-only enforced in the DB, not the app: `CREATE RULE recipe_no_update/no_delete` and `sat_no_update/no_delete` are `DO INSTEAD NOTHING`. AC-7 verifies these by attempting an UPDATE/DELETE and asserting nothing changed.
- Genealogy index `idx_unit_genealogy` on `(body_lot_id, vessel_lot_id, cap_lot_id, solution_lot_id)` backs the AC-2 P95 < 5 s recall query.

## Critical Rules

These come from `constitution.md` (C1–C10 checklist, ratified 2026-08-05). Constitution beats spec, plan, tasks, and code; violations must be recorded in `plan.md` Complexity Tracking with an approver.

1. **Real-time control boundary (I, non-negotiable)** — no ms-level control in Java/Python/JS. The *only* permitted write to the PLC is recipe parameter download; everything else is read-only.
2. **Equipment availability first (II)** — every upper component is non-essential. Kafka down → edge gateway spills to `/var/spill` (persistent volume, mandatory) and keeps collecting. Prediction service down → MES and dashboard still work. LLM down → template fallback emits the same numbers.
3. **Append-only measurements (III)** — never UPDATE/DELETE measurement, event, or judgment tables. Corrections are new records; recipes get new versions.
4. **LLM generates no numbers (IV, non-negotiable)** — all probabilities and values come from deterministic models and SQL. Every claim carries a source (model ID, window timestamp, incident number, or SOP name). `assert_no_invented_numbers` enforces this as a regression test.
5. **Wettability call order** — in `UnitAssembler.handleSt05`, call `wettability.annotate()` **before** `dispense.save()`. Reversed, every wettability field is NULL and P3 plus AC-4 collapse. This is the most frequently broken line in the codebase.
6. **Channel independence (VI)** — the 5 ST05 channels get independent X̄-R charts plus inter-channel ANOVA. Never pool them into one control chart; pooled variance hides single-channel drift.
7. **Elapsed time is a quality variable (VII)** — `plasma_to_dispense_ms` must be measured and stored per unit. Designs that discard it are rejected.
8. **Contract numbers are computed, not hardcoded (VIII)** — SAT formula lives in configuration (`SAT_*` env vars → `SatProperties`), and each judgment snapshot records the config used, so "how did you get that number" is answerable on-site.
9. **Prediction needs evidence (X)** — every prediction returns value + contributing features (`drivers`) + actionable `recommendation`. Thin data → explicit `confidence: "low"`, never a confident sentence. AC-5 fails the build if any prediction has empty drivers or recommendation.
10. **Feature order is frozen** — changing `FEATURE_NAMES` in `prediction-service/app/models/features.py` (asserted `len == 64`) invalidates every stored vector. Reindex afterward: `python -m app.training.reindex`.

## Fault Scenario Injection

Normal-only data validates neither the predictors nor the RAG. The simulator's HTTP control port accepts:

```bash
curl -X POST localhost:4841/scenario -d '{"type":"cap_jam","atMinute":40}'                      # P2
curl -X POST localhost:4841/scenario -d '{"type":"dispense_drift","channel":3,"ratePerMin":0.0015}'  # P1
curl -X POST localhost:4841/scenario -d '{"type":"downstream_stop","minutes":3}'                 # P3 ★ buffer dwell
curl -X POST localhost:4841/scenario -d '{"type":"plasma_mismatch"}'                             # RF mismatch
```

`make scenario-cap-jam`, `make scenario-drift`, `make scenario-stop` are shorthands. Switching to real equipment: `docker compose stop plc-simulator`, change `OPCUA_ENDPOINT` in `.env`. No code changes.

## Contract-Critical Open Items

- **Tag interface (Phase 0, T001–T009)** must be frozen inside contract clause 5 stage 1 (3 weeks); after design approval, new tags cost control-panel rework. Default rule: **if unsure, include the tag.** Missing `ST04.ExitTimestamp` + `ST05.EntryTimestamp` kills P3 entirely; missing `LINE.IndexDoneTrigger` makes unit-level genealogy impossible.
- **SAT criteria (NC-2..NC-5)** — the 98.7 % figure is undefined: availability vs yield vs OEE must be agreed in writing, along with measurement window (4 h recommended), warm-up exclusion (first 30 min), and excluded downtime categories.
- **Takt** — 6.0 s × 600 ea = exactly 3600 s, i.e. 0 % margin. At 92 % availability the required takt is 5.52 s; simulator and recipe defaults are 5400 ms for this reason. Unless 5.4–5.5 s is agreed at design approval, 600 ea/hr is structurally unreachable at SAT.
- Per contract clause 7 this entire platform is **outside** the base equipment contract scope — separate SOW, with only OPC UA tag exposure folded into the base contract.

## Workflow

Managed with spec-kit: constitution → specify → plan → tasks → implement. Note that `README.md` references `.specify/memory/`, `specs/001-vstar-mes-platform/`, and `docs/` — **none of these directories exist in this repo**; only `constitution.md` and `tasks.md` at root survived.

1. Find the task number in `tasks.md` before writing code (`[P]` = parallelizable, `[G]` = gate).
2. Do not advance past a phase without clearing its `[G]` gate tasks.
3. Run the C1–C10 Constitution Check at phase end.

CI (`.github/workflows/ci.yml`) runs Python tests with coverage, applies `db/migrations/V1__init.sql` to a `vstar_test` database, runs `verify-acceptance.sh` (currently `|| true`), then builds and pushes five Docker images to GHCR, Trivy + TruffleHog scans, staging deploy, and a k6 load test at `tests/performance/load-test.js` (file does not exist yet).

Kubernetes manifests for all services live in `k8s/` (untracked at present) as an alternative to docker-compose.
