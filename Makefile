.PHONY: help up down restart logs verify topics seed-knowledge db-shell tag-spec sim clean

# Default target
help:
	@echo "V-STAR MES Platform - Make Commands"
	@echo ""
	@echo "  make up              - Start all services"
	@echo "  make down            - Stop all services"
	@echo "  make restart         - Restart all services"
	@echo "  make logs            - View logs (all services)"
	@echo "  make logs-[service]  - View logs for specific service"
	@echo "  make verify          - Run acceptance tests (AC-1 to AC-10)"
	@echo "  make topics          - Create Kafka topics"
	@echo "  make seed-knowledge  - Seed RAG knowledge base"
	@echo "  make db-shell        - Open PostgreSQL shell"
	@echo "  make tag-spec        - Generate tag interface specification"
	@echo "  make sim             - Start PLC simulator only"
	@echo "  make clean           - Remove volumes and clean up"
	@echo ""
	@echo "Services: postgres, redpanda, plc-simulator, edge-gateway,"
	@echo "          mes-core, prediction, dashboard, grafana"

# Service management
up:
	@echo "Starting V-STAR MES Platform..."
	@cp -n .env.example .env 2>/dev/null || true
	docker-compose up -d
	@echo "Waiting for services to be ready..."
	@sleep 10
	@echo "Platform started at:"
	@echo "  Dashboard: http://localhost:3000"
	@echo "  Grafana:   http://localhost:3001 (admin/admin)"
	@echo "  MES API:   http://localhost:8080"
	@echo "  Prediction: http://localhost:8000"
	@echo "  PLC Sim:   http://localhost:4841/status"

down:
	docker-compose down

restart:
	docker-compose restart

# Logs
logs:
	docker-compose logs -f --tail=100

logs-edge:
	docker-compose logs -f edge-gateway --tail=100

logs-mes:
	docker-compose logs -f mes-core --tail=100

logs-prediction:
	docker-compose logs -f prediction --tail=100

logs-dashboard:
	docker-compose logs -f dashboard --tail=100

logs-sim:
	docker-compose logs -f plc-simulator --tail=100

# Verification
verify:
	@echo "Running acceptance criteria verification..."
	@chmod +x verify-acceptance.sh
	@./verify-acceptance.sh

# Kafka topics
topics:
	@echo "Creating Kafka topics..."
	@chmod +x scripts/create-topics.sh
	@./scripts/create-topics.sh

# Seed knowledge base
seed-knowledge:
	@echo "Seeding RAG knowledge base..."
	docker-compose exec prediction python -c "import app.seed; app.seed.run()"

# Database access
db-shell:
	docker-compose exec postgres psql -U vstar -d vstar

db-backup:
	@echo "Backing up database..."
	docker-compose exec postgres pg_dump -U vstar vstar > backup_$(shell date +%Y%m%d_%H%M%S).sql

# Tag specification
tag-spec:
	@echo "Generating tag interface specification..."
	docker-compose exec edge-gateway java -cp /app/edge-gateway.jar \
		kr.bruin.vstar.edge.TagCatalog > docs/tag-interface-spec.md
	@echo "Tag specification saved to docs/tag-interface-spec.md"

# PLC Simulator only
sim:
	docker-compose up -d plc-simulator
	@echo "PLC Simulator started at:"
	@echo "  OPC UA: opc.tcp://localhost:4840/vstar/"
	@echo "  HTTP API: http://localhost:4841"

# Scenario injection
scenario-cap-jam:
	curl -X POST http://localhost:4841/scenario \
		-H "Content-Type: application/json" \
		-d '{"type":"cap_jam","atMinute":40}'

scenario-drift:
	curl -X POST http://localhost:4841/scenario \
		-H "Content-Type: application/json" \
		-d '{"type":"dispense_drift","channel":3,"ratePerMin":0.0015}'

scenario-stop:
	curl -X POST http://localhost:4841/scenario \
		-H "Content-Type: application/json" \
		-d '{"type":"downstream_stop","minutes":3}'

# Cleanup
clean:
	docker-compose down -v
	rm -rf spill/
	@echo "Cleaned up volumes and temporary files"

# Development helpers
build:
	docker-compose build

build-no-cache:
	docker-compose build --no-cache

ps:
	docker-compose ps

top:
	docker-compose top