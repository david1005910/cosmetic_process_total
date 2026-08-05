#!/bin/bash
# Create Kafka topics for V-STAR MES Platform

KAFKA_CONTAINER="cosmetic_process_total-redpanda-1"
KAFKA_BROKER="redpanda:9092"

echo "Creating Kafka topics..."

# Create topics
docker exec $KAFKA_CONTAINER rpk topic create vstar.unit.snapshot \
  --brokers $KAFKA_BROKER \
  --partitions 3 \
  --replicas 1

docker exec $KAFKA_CONTAINER rpk topic create vstar.tag.samples \
  --brokers $KAFKA_BROKER \
  --partitions 3 \
  --replicas 1

docker exec $KAFKA_CONTAINER rpk topic create vstar.events \
  --brokers $KAFKA_BROKER \
  --partitions 3 \
  --replicas 1

docker exec $KAFKA_CONTAINER rpk topic create vstar.alarms \
  --brokers $KAFKA_BROKER \
  --partitions 1 \
  --replicas 1

echo "Topics created successfully!"

# List topics
echo ""
echo "Available topics:"
docker exec $KAFKA_CONTAINER rpk topic list --brokers $KAFKA_BROKER